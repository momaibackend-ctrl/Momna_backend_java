package com.momna.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.momna.modules.auth.application.EmailChallengeDelivery;
import com.momna.modules.auth.infrastructure.AuthSessionRepository;
import com.momna.modules.checkin.infrastructure.CheckinSessionRepository;
import com.momna.modules.checkin.infrastructure.CheckinSessionEntity;
import com.momna.modules.checkin.domain.CheckinPhase;
import com.momna.modules.profile.infrastructure.*;
import com.momna.modules.lifecycle.infrastructure.*;
import com.momna.modules.lifecycle.domain.LifecyclePeriod;
import org.springframework.beans.factory.annotation.Autowired;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Real HTTP + PostgreSQL E2E. Only the external email delivery is substituted,
 * in this test ApplicationContext; there is no test endpoint or backdoor.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@Import(AuthenticatedApiHttpE2eTest.DeliveryConfig.class)
class AuthenticatedApiHttpE2eTest {
    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry properties) {
        properties.add("DATABASE_URL", POSTGRES::getJdbcUrl);
        properties.add("DATABASE_USER", POSTGRES::getUsername);
        properties.add("DATABASE_PASSWORD", POSTGRES::getPassword);
        properties.add("MOMNA_REDIS_ENABLED", () -> "false");
        properties.add("MOMNA_OBJECT_STORAGE_ENABLED", () -> "false");
    }

    private static final AtomicReference<String> DELIVERED_CODE = new AtomicReference<>();
    private final HttpClient client = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10)).build();
    private final ObjectMapper json = new ObjectMapper();

    @Value("${local.server.port}")
    int port;

    @Autowired AuthSessionRepository authSessions;
    @Autowired CheckinSessionRepository checkinSessions;
    @Autowired UserProfileRepository userProfiles;
    @Autowired LifecyclePeriodHistoryRepository lifecycleHistory;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    @TestConfiguration(proxyBeanMethods = false)
    static class DeliveryConfig {
        @Bean
        @org.springframework.context.annotation.Primary // SmtpEmailChallengeDelivery is also a bean
        EmailChallengeDelivery testEmailDelivery() {
            return (email, code) -> DELIVERED_CODE.set(code);
        }
    }

    private HttpResponse<String> post(String path, String body, String bearer) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/json");
        if (bearer != null) req.header("Authorization", "Bearer " + bearer);
        return client.send(req.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path, String bearer) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if (bearer != null) req.header("Authorization", "Bearer " + bearer);
        return client.send(req.GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void emailSignInRefreshRotationAndRefreshReuseRevocation() throws Exception {
        String email = "e2e-" + UUID.randomUUID() + "@example.test";
        DELIVERED_CODE.set(null);

        var challenge = post("/api/v1/auth/email/challenges",
            json.createObjectNode().put("email", email).toString(), null);
        assertEquals(202, challenge.statusCode(), challenge.body());
        String challengeId = json.readTree(challenge.body()).path("challengeId").asText();
        assertFalse(challengeId.isBlank());
        String code = DELIVERED_CODE.get();
        assertNotNull(code, "Fake delivery in test-only context must receive OTP");

        var completeBody = json.createObjectNode()
            .put("email",email).put("challengeId",challengeId).put("code",code)
            .put("deviceLabel","Automated E2E").toString();
        var login = post("/api/v1/auth/email/complete", completeBody, null);
        assertEquals(200,login.statusCode(),login.body());
        JsonNode loginJson = json.readTree(login.body());
        String access = loginJson.path("accessCredential").asText();
        String refresh = loginJson.path("refreshCredential").asText();
        assertFalse(access.isBlank());
        assertFalse(refresh.isBlank());

        var current = get("/api/v1/me/session",access);
        assertEquals(200,current.statusCode(),current.body());

        var rotation = post("/api/v1/auth/refresh",
            json.createObjectNode().put("refreshCredential",refresh).toString(),null);
        assertEquals(200,rotation.statusCode(),rotation.body());
        String secondAccess = json.readTree(rotation.body()).path("accessCredential").asText();
        assertFalse(secondAccess.isBlank());
        assertNotEquals(access,secondAccess);
        assertEquals(200,get("/api/v1/me/session",secondAccess).statusCode());

        // Kotlin contract: a reused refresh token revokes the entire session family.
        var reuse = post("/api/v1/auth/refresh",
            json.createObjectNode().put("refreshCredential",refresh).toString(),null);
        assertEquals(401,reuse.statusCode(),reuse.body());
        assertEquals(401,get("/api/v1/me/session",secondAccess).statusCode(),
            "Replay must invalidate access in the same family");
    }

    @Test
    void onboardingRouterCanStartResumeAndReplayWithoutDuplicatingInstance() throws Exception {
        String email = "router-" + UUID.randomUUID() + "@example.test";
        DELIVERED_CODE.set(null);
        var challenge = post("/api/v1/auth/email/challenges",
            json.createObjectNode().put("email",email).toString(),null);
        assertEquals(202,challenge.statusCode(),challenge.body());
        var challengeId = json.readTree(challenge.body()).path("challengeId").asText();
        var code = DELIVERED_CODE.get();
        assertNotNull(code);
        var login = post("/api/v1/auth/email/complete",
            json.createObjectNode().put("email",email).put("challengeId",challengeId)
                .put("code",code).toString(),null);
        assertEquals(200,login.statusCode(),login.body());
        String access = json.readTree(login.body()).path("accessCredential").asText();
        assertFalse(access.isBlank());

        var key = "router-e2e-" + UUID.randomUUID();
        var body = json.createObjectNode().put("flowType","LIFECYCLE_ROUTER").toString();
        var request = HttpRequest.newBuilder(
            URI.create("http://127.0.0.1:" + port + "/api/v1/flow-instances"))
            .header("Content-Type","application/json")
            .header("Authorization","Bearer " + access)
            .header("Idempotency-Key",key)
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
        var started = client.send(request,HttpResponse.BodyHandlers.ofString());
        assertEquals(200,started.statusCode(),started.body());
        var state = json.readTree(started.body());
        var instanceId = state.path("instanceId").asText();
        assertFalse(instanceId.isBlank());
        assertEquals("IN_PROGRESS",state.path("status").asText());

        var resumed = get("/api/v1/flow-instances/"+instanceId,access);
        assertEquals(200,resumed.statusCode(),resumed.body());
        assertEquals(instanceId,json.readTree(resumed.body()).path("instanceId").asText());

        var replay = client.send(request,HttpResponse.BodyHandlers.ofString());
        assertEquals(200,replay.statusCode(),replay.body());
        var replayed = json.readTree(replay.body());
        assertEquals(instanceId,replayed.path("instanceId").asText());
        assertTrue(replayed.path("idempotentReplay").asBoolean());
    }

    private HttpResponse<String> postWithKey(String path, String body,
                                             String bearer, String key) throws Exception {
        return client.send(HttpRequest.newBuilder(
            URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type","application/json")
            .header("Authorization","Bearer " + bearer)
            .header("Idempotency-Key",key)
            .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> patchWithKey(String path, String body,
                                              String bearer, String key) throws Exception {
        return client.send(HttpRequest.newBuilder(
            URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type","application/json")
            .header("Authorization","Bearer " + bearer)
            .header("Idempotency-Key",key)
            .method("PATCH",HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void checkinDraftPartialRemoveSubmitReplayAndImmutableFinalState() throws Exception {
        String email = "checkin-" + UUID.randomUUID() + "@example.test";
        DELIVERED_CODE.set(null);
        var challenge = post("/api/v1/auth/email/challenges",
            json.createObjectNode().put("email",email).toString(),null);
        assertEquals(202,challenge.statusCode(),challenge.body());
        String challengeId = json.readTree(challenge.body()).path("challengeId").asText();
        String code = DELIVERED_CODE.get();
        assertNotNull(code);
        var login = post("/api/v1/auth/email/complete", json.createObjectNode()
            .put("email",email).put("challengeId",challengeId).put("code",code)
            .toString(),null);
        assertEquals(200,login.statusCode(),login.body());
        var credential = json.readTree(login.body());
        String access = credential.path("accessCredential").asText();
        String authSessionId = credential.path("session").path("sessionId").asText();
        String userId = authSessions.findById(authSessionId).orElseThrow().getUserId();

        // Seed only prerequisite canonical profile/lifecycle records. All Check-in
        // transitions below go through actual authenticated HTTP controllers.
        Instant now = Instant.now();
        var profile = new UserProfileEntity(userId,now);
        profile.updateLocalization("en","en-US","US","UTC",now);
        userProfiles.saveAndFlush(profile);
        lifecycleHistory.saveAndFlush(new LifecyclePeriodHistoryEntity(
            UUID.randomUUID().toString(),userId,LifecyclePeriod.CYCLE,
            null,now.minusSeconds(86400),null,"test-fixture",1.0,true
        ));

        var today = get("/api/v1/check-in/today",access);
        assertEquals(200,today.statusCode(),today.body());
        assertTrue(json.readTree(today.body()).path("phases").isArray());
        String phase = LocalTime.now(ZoneOffset.UTC).isBefore(LocalTime.NOON)
            ? "MORNING" : "EVENING";
        var started = postWithKey("/api/v1/check-in/sessions",
            json.createObjectNode().put("phase",phase).toString(),access,
            "checkin-start-" + UUID.randomUUID());
        assertEquals(201,started.statusCode(),started.body());
        var initial=json.readTree(started.body());
        assertEquals("DRAFT",initial.path("status").asText());
        String sessionId=initial.path("sessionId").asText();
        long revision=initial.path("revision").asLong();
        String item=initial.path("items").get(0).path("itemCode").asText();
        assertFalse(item.isBlank());
        String endpoint="/api/v1/check-in/sessions/"+sessionId;

        var body1=json.createObjectNode().put("expectedRevision",revision);
        var changes1=body1.putArray("answerChanges");
        changes1.addObject().put("itemCode",item).put("value",1);
        var partial=patchWithKey(endpoint,body1.toString(),access,
            "checkin-answer-"+UUID.randomUUID());
        assertEquals(200,partial.statusCode(),partial.body());
        var partialJson=json.readTree(partial.body());
        assertEquals("PARTIAL",partialJson.path("status").asText());
        assertTrue(partialJson.path("revision").asLong()>revision);
        revision=partialJson.path("revision").asLong();

        var body2=json.createObjectNode().put("expectedRevision",revision);
        body2.putArray("answerChanges").addObject().put("itemCode",item).putNull("value");
        var removed=patchWithKey(endpoint,body2.toString(),access,
            "checkin-remove-"+UUID.randomUUID());
        assertEquals(200,removed.statusCode(),removed.body());
        var removedJson=json.readTree(removed.body());
        assertEquals("DRAFT",removedJson.path("status").asText());
        revision=removedJson.path("revision").asLong();

        var body3=json.createObjectNode().put("expectedRevision",revision);
        body3.putArray("answerChanges").addObject().put("itemCode",item).put("value",2);
        var second=patchWithKey(endpoint,body3.toString(),access,
            "checkin-second-"+UUID.randomUUID());
        assertEquals(200,second.statusCode(),second.body());
        revision=json.readTree(second.body()).path("revision").asLong();

        var submitBody=json.createObjectNode().put("expectedRevision",revision).toString();
        String submitKey="checkin-submit-"+UUID.randomUUID();
        var submit=postWithKey(endpoint+"/submit",submitBody,access,submitKey);
        assertEquals(200,submit.statusCode(),submit.body());
        assertEquals("SUBMITTED",json.readTree(submit.body())
            .path("session").path("status").asText());

        var replay=postWithKey(endpoint+"/submit",submitBody,access,submitKey);
        assertEquals(200,replay.statusCode(),replay.body());
        assertEquals("SUBMITTED",json.readTree(replay.body())
            .path("session").path("status").asText());

        var saved=get(endpoint,access);
        assertEquals(200,saved.statusCode(),saved.body());
        assertEquals("SUBMITTED",json.readTree(saved.body()).path("status").asText());

        var blocked=patchWithKey(endpoint,body3.toString(),access,
            "checkin-after-final-"+UUID.randomUUID());
        assertEquals(409,blocked.statusCode(),blocked.body());
    }

    @Test
    void accountProfileConsentLifecycleAndBillingHttpContracts() throws Exception {
        String email="account-"+UUID.randomUUID()+"@example.test";
        DELIVERED_CODE.set(null);
        var ch=post("/api/v1/auth/email/challenges",
            json.createObjectNode().put("email",email).toString(),null);
        assertEquals(202,ch.statusCode(),ch.body());
        var login=post("/api/v1/auth/email/complete",
            json.createObjectNode().put("email",email)
                .put("challengeId",json.readTree(ch.body()).path("challengeId").asText())
                .put("code",DELIVERED_CODE.get()).toString(),null);
        assertEquals(200,login.statusCode(),login.body());
        var credentials=json.readTree(login.body());
        String bearer=credentials.path("accessCredential").asText();
        String userId=authSessions.findById(credentials.path("session")
            .path("sessionId").asText()).orElseThrow().getUserId();

        var profile=new UserProfileEntity(userId,Instant.now());
        profile.updateLocalization("en","en-US","US","UTC",Instant.now());
        userProfiles.saveAndFlush(profile);
        var initial=get("/api/v1/me/profile",bearer);
        assertEquals(200,initial.statusCode(),initial.body());
        long originalVersion=json.readTree(initial.body()).path("version").asLong();

        var preferences=json.createObjectNode().put("measurementSystem","METRIC")
            .put("expectedVersion",originalVersion);
        preferences.putObject("unitPreferences").put("weight","kg");
        preferences.putObject("notificationPreferences").put("daily",true);
        var updated=client.send(HttpRequest.newBuilder(
            URI.create("http://127.0.0.1:"+port+"/api/v1/me/profile/preferences"))
            .header("Content-Type","application/json")
            .header("Authorization","Bearer "+bearer)
            .method("PATCH",HttpRequest.BodyPublishers.ofString(preferences.toString()))
            .build(),HttpResponse.BodyHandlers.ofString());
        assertEquals(200,updated.statusCode(),updated.body());
        long newVersion=json.readTree(updated.body()).path("version").asLong();
        assertTrue(newVersion>originalVersion);

        var local=json.createObjectNode().put("preferredLanguage","es")
            .put("locale","es-ES").put("countryRegion","ES")
            .put("timezone","Europe/Madrid").put("expectedVersion",newVersion);
        var localized=client.send(HttpRequest.newBuilder(
            URI.create("http://127.0.0.1:"+port+"/api/v1/me/profile/localization"))
            .header("Content-Type","application/json")
            .header("Authorization","Bearer "+bearer)
            .method("PATCH",HttpRequest.BodyPublishers.ofString(local.toString()))
            .build(),HttpResponse.BodyHandlers.ofString());
        assertEquals(200,localized.statusCode(),localized.body());
        assertEquals("Europe/Madrid",json.readTree(localized.body())
            .path("timezone").asText());

        // Optimistic locking must reject writes based on stale profile versions.
        var stale=client.send(HttpRequest.newBuilder(
            URI.create("http://127.0.0.1:"+port+"/api/v1/me/profile/localization"))
            .header("Content-Type","application/json")
            .header("Authorization","Bearer "+bearer)
            .method("PATCH",HttpRequest.BodyPublishers.ofString(local.toString()))
            .build(),HttpResponse.BodyHandlers.ofString());
        assertEquals(409,stale.statusCode(),stale.body());

        var consentBody=json.createObjectNode().put("policyVersion","1").toString();
        var granted=post("/api/v1/me/consents/privacy/grant",consentBody,bearer);
        assertEquals(200,granted.statusCode(),granted.body());
        assertEquals("GRANTED",json.readTree(granted.body()).path("state").asText());
        assertEquals(200,get("/api/v1/me/consents",bearer).statusCode());
        var withdrawn=post("/api/v1/me/consents/privacy/withdraw",consentBody,bearer);
        assertEquals(200,withdrawn.statusCode(),withdrawn.body());
        assertEquals("WITHDRAWN",json.readTree(withdrawn.body()).path("state").asText());

        lifecycleHistory.saveAndFlush(new LifecyclePeriodHistoryEntity(
            UUID.randomUUID().toString(),userId,LifecyclePeriod.CYCLE,
            null,Instant.now().minusSeconds(3600),null,"test-fixture",1.0,true));
        var lifecycle=get("/api/v1/me/lifecycle",bearer);
        assertEquals(200,lifecycle.statusCode(),lifecycle.body());
        assertEquals("CYCLE",json.readTree(lifecycle.body()).path("primary")
            .path("period").asText());
        assertEquals(200,get("/api/v1/me/lifecycle/history",bearer).statusCode());

        assertEquals(200,get("/api/v1/me/entitlements",bearer).statusCode());
        assertEquals(200,get("/api/v1/me/subscription",bearer).statusCode());
        assertEquals(200,get("/api/v1/me/account-center",bearer).statusCode());
        assertEquals(200,get("/api/v1/me/sessions",bearer).statusCode());
    }

    @Test
    void allSevenPeriodOnboardingRoutesStartResumeAndReplay() throws Exception {
        String email = "period-e2e-" + UUID.randomUUID() + "@example.test";
        DELIVERED_CODE.set(null);
        var challenge = post("/api/v1/auth/email/challenges",
            json.createObjectNode().put("email",email).toString(),null);
        assertEquals(202,challenge.statusCode(),challenge.body());
        var credentials = post("/api/v1/auth/email/complete",
            json.createObjectNode().put("email",email)
                .put("challengeId",json.readTree(challenge.body()).path("challengeId").asText())
                .put("code",DELIVERED_CODE.get()).toString(),null);
        assertEquals(200,credentials.statusCode(),credentials.body());
        String bearer = json.readTree(credentials.body()).path("accessCredential").asText();
        assertFalse(bearer.isBlank());

        for (String period : java.util.List.of(
            "MENARCHE", "CYCLE", "PLANNING", "PREGNANCY",
            "POSTPARTUM", "PERIMENOPAUSE", "MENOPAUSE"
        )) {
            String key = "period-" + period + "-" + UUID.randomUUID();
            String requestBody = json.createObjectNode()
                .put("flowType","PERIOD_ONBOARDING").put("period",period).toString();
            var request = HttpRequest.newBuilder(URI.create(
                "http://127.0.0.1:" + port + "/api/v1/flow-instances"
            )).header("Content-Type","application/json")
                .header("Authorization","Bearer " + bearer)
                .header("Idempotency-Key",key)
                .POST(HttpRequest.BodyPublishers.ofString(requestBody)).build();
            var started = client.send(request,HttpResponse.BodyHandlers.ofString());
            assertEquals(200,started.statusCode(),period + ": " + started.body());
            var state = json.readTree(started.body());
            assertEquals("IN_PROGRESS",state.path("status").asText(),period);
            assertEquals("period-onboarding-"+period.toLowerCase(java.util.Locale.ROOT),
                state.path("definitionKey").asText(),period);
            String instanceId = state.path("instanceId").asText();
            assertFalse(instanceId.isBlank(),period);
            assertTrue(state.path("currentStep").hasNonNull("fieldId"),period);
            var resumed = get("/api/v1/flow-instances/"+instanceId,bearer);
            assertEquals(200,resumed.statusCode(),period + ": " + resumed.body());
            assertEquals(instanceId,json.readTree(resumed.body()).path("instanceId").asText(),period);
            var replay = client.send(request,HttpResponse.BodyHandlers.ofString());
            assertEquals(200,replay.statusCode(),period + ": " + replay.body());
            assertEquals(instanceId,json.readTree(replay.body()).path("instanceId").asText(),period);
            assertTrue(json.readTree(replay.body()).path("idempotentReplay").asBoolean(),period);
        }
    }

    @Test
    void onboardingCycleSkipBackAnswerReplayAndStaleRevision() throws Exception {
        String email="cycle-transition-"+UUID.randomUUID()+"@example.test";
        DELIVERED_CODE.set(null);
        var challenge=post("/api/v1/auth/email/challenges",
            json.createObjectNode().put("email",email).toString(),null);
        assertEquals(202,challenge.statusCode(),challenge.body());
        var login=post("/api/v1/auth/email/complete",
            json.createObjectNode().put("email",email)
                .put("challengeId",json.readTree(challenge.body()).path("challengeId").asText())
                .put("code",DELIVERED_CODE.get()).toString(),null);
        assertEquals(200,login.statusCode(),login.body());
        String token=json.readTree(login.body()).path("accessCredential").asText();
        String startKey="cycle-start-"+UUID.randomUUID();
        var started=postWithKey("/api/v1/flow-instances",
            json.createObjectNode().put("flowType","PERIOD_ONBOARDING")
                .put("period","CYCLE").toString(),token,startKey);
        assertEquals(200,started.statusCode(),started.body());
        var initial=json.readTree(started.body());
        String id=initial.path("instanceId").asText();
        String firstStep=initial.path("currentStep").path("stepId").asText();
        String firstField=initial.path("currentStep").path("fieldId").asText();
        int version=initial.path("definitionVersion").asInt();
        long revision=initial.path("revision").asLong();
        assertTrue(initial.path("currentStep").path("skippable").asBoolean());

        var skipBody=json.createObjectNode().put("expectedDefinitionVersion",version)
            .put("expectedRevision",revision).toString();
        var skipped=postWithKey("/api/v1/flow-instances/"+id+"/steps/"+firstStep+"/skip",
            skipBody,token,"skip-"+UUID.randomUUID());
        assertEquals(200,skipped.statusCode(),skipped.body());
        var skippedJson=json.readTree(skipped.body());
        assertTrue(skippedJson.path("revision").asLong()>revision);
        revision=skippedJson.path("revision").asLong();

        var backBody=json.createObjectNode().put("expectedDefinitionVersion",version)
            .put("expectedRevision",revision).toString();
        var back=postWithKey("/api/v1/flow-instances/"+id+"/actions/BACK",
            backBody,token,"back-"+UUID.randomUUID());
        assertEquals(200,back.statusCode(),back.body());
        var returned=json.readTree(back.body());
        assertEquals(firstStep,returned.path("currentStep").path("stepId").asText());
        long beforeAnswer=returned.path("revision").asLong();

        var answerBody=json.createObjectNode().put("expectedDefinitionVersion",version)
            .put("expectedRevision",beforeAnswer).put("mode","SUBMIT");
        answerValue(answerBody,returned.path("currentStep"),"track_cycle");
        String answerKey="answer-"+UUID.randomUUID();
        String path="/api/v1/flow-instances/"+id+"/answers/"+firstField;
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path))
            .header("Content-Type","application/json")
            .header("Authorization","Bearer "+token)
            .header("Idempotency-Key",answerKey)
            .PUT(HttpRequest.BodyPublishers.ofString(answerBody.toString())).build();
        var answered=client.send(request,HttpResponse.BodyHandlers.ofString());
        if (answered.statusCode() != 200) System.err.println("ONBOARDING_ANSWER_FAILURE HTTP="+answered.statusCode()+" body="+answered.body());
        assertEquals(200,answered.statusCode(),answered.body());
        var answeredJson=json.readTree(answered.body());
        assertTrue(answeredJson.path("revision").asLong()>beforeAnswer);
        assertFalse(answeredJson.path("idempotentReplay").asBoolean());

        var replay=client.send(request,HttpResponse.BodyHandlers.ofString());
        assertEquals(200,replay.statusCode(),replay.body());
        assertTrue(json.readTree(replay.body()).path("idempotentReplay").asBoolean());
        assertEquals(answeredJson.path("revision").asLong(),
            json.readTree(replay.body()).path("revision").asLong());

        var staleRequest=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path))
            .header("Content-Type","application/json")
            .header("Authorization","Bearer "+token)
            .header("Idempotency-Key","stale-"+UUID.randomUUID())
            .PUT(HttpRequest.BodyPublishers.ofString(answerBody.toString())).build();
        var stale=client.send(staleRequest,HttpResponse.BodyHandlers.ofString());
        assertEquals(409,stale.statusCode(),stale.body());
    }

    @Test
    void onboardingCycleCompletesAllRequiredScreensAndRecoversResult() throws Exception {
        String email="complete-cycle-"+UUID.randomUUID()+"@example.test";
        DELIVERED_CODE.set(null);
        var challenge=post("/api/v1/auth/email/challenges",
            json.createObjectNode().put("email",email).toString(),null);
        assertEquals(202,challenge.statusCode(),challenge.body());
        var login=post("/api/v1/auth/email/complete",
            json.createObjectNode().put("email",email)
                .put("challengeId",json.readTree(challenge.body()).path("challengeId").asText())
                .put("code",DELIVERED_CODE.get()).toString(),null);
        assertEquals(200,login.statusCode(),login.body());
        String token=json.readTree(login.body()).path("accessCredential").asText();
        var start=postWithKey("/api/v1/flow-instances",
            json.createObjectNode().put("flowType","PERIOD_ONBOARDING")
                .put("period","CYCLE").toString(),token,"start-"+UUID.randomUUID());
        assertEquals(200,start.statusCode(),start.body());
        var state=json.readTree(start.body());
        String id=state.path("instanceId").asText();
        int version=state.path("definitionVersion").asInt();
        String root="/api/v1/flow-instances/"+id;

        var premature=postWithKey(root+"/complete",
            json.createObjectNode().put("expectedDefinitionVersion",version)
                .put("expectedRevision",state.path("revision").asLong()).toString(),
            token,"premature-"+UUID.randomUUID());
        assertEquals(409,premature.statusCode(),premature.body());

        // ONB-API-01: the step says what an answer may be, and a value outside it is refused.
        var firstStep=state.path("currentStep");
        assertEquals("onboarding.cycle.goals",firstStep.path("fieldId").asText(),firstStep.toString());
        assertEquals("OBJECT",firstStep.path("dataType").asText());
        assertTrue(firstStep.path("options").toString().contains("know_next_period"),firstStep.toString());
        var invalidBody=json.createObjectNode().put("expectedDefinitionVersion",version)
            .put("expectedRevision",state.path("revision").asLong()).put("mode","SUBMIT");
        invalidBody.putObject("value").put("kind","ENUM").put("value","no");
        var invalid=client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+
            root+"/answers/onboarding.cycle.goals"))
            .header("Content-Type","application/json")
            .header("Authorization","Bearer "+token)
            .header("Idempotency-Key","cycle-invalid-"+UUID.randomUUID())
            .PUT(HttpRequest.BodyPublishers.ofString(invalidBody.toString())).build(),
            HttpResponse.BodyHandlers.ofString());
        assertEquals(422,invalid.statusCode(),invalid.body());
        assertEquals("INVALID_FIELD_VALUE",json.readTree(invalid.body()).path("code").asText());
        assertEquals(state.path("revision").asLong(),json.readTree(get(root,token).body()).path("revision").asLong(),
            "a refused answer changes nothing");

        int answered=0;
        while (state.path("currentStep").isObject() && answered<100) {
            var step=state.path("currentStep");
            String field=step.path("fieldId").asText();
            var body=json.createObjectNode().put("expectedDefinitionVersion",version)
                .put("expectedRevision",state.path("revision").asLong())
                .put("mode","SUBMIT");
            answerValue(body,state.path("currentStep"),"no");
            var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+
                root+"/answers/"+field))
                .header("Content-Type","application/json")
                .header("Authorization","Bearer "+token)
                .header("Idempotency-Key","cycle-field-"+answered+"-"+UUID.randomUUID())
                .PUT(HttpRequest.BodyPublishers.ofString(body.toString())).build();
            var updated=client.send(request,HttpResponse.BodyHandlers.ofString());
            assertEquals(200,updated.statusCode(),"field="+field+" "+updated.body());
            var next=json.readTree(updated.body());
            assertTrue(next.path("revision").asLong()>state.path("revision").asLong(),field);
            state=next;
            answered++;
        }
        assertTrue(answered>=10,"Cycle onboarding must exercise real user screens");
        assertTrue(answered<100,"Cycle flow must terminate, not loop");
        assertTrue(state.path("currentStep").isMissingNode() || state.path("currentStep").isNull(),
            "No required/optional step should remain after answering");

        var finished=postWithKey(root+"/complete",
            json.createObjectNode().put("expectedDefinitionVersion",version)
                .put("expectedRevision",state.path("revision").asLong()).toString(),
            token,"complete-"+UUID.randomUUID());
        assertEquals(200,finished.statusCode(),finished.body());
        assertTrue(json.readTree(finished.body()).path("completed").asBoolean());
        var recovered=get(root+"/result",token);
        assertEquals(200,recovered.statusCode(),recovered.body());
        assertTrue(json.readTree(recovered.body()).path("completed").asBoolean());
        assertEquals(answered,json.readTree(recovered.body()).path("answers").size());
    }

    @Test
    void remainingSixPeriodOnboardingsCompleteOverHttp() throws Exception {
        String email="all-periods-"+UUID.randomUUID()+"@example.test";
        DELIVERED_CODE.set(null);
        var challenge=post("/api/v1/auth/email/challenges",
            json.createObjectNode().put("email",email).toString(),null);
        assertEquals(202,challenge.statusCode(),challenge.body());
        var login=post("/api/v1/auth/email/complete",
            json.createObjectNode().put("email",email)
                .put("challengeId",json.readTree(challenge.body()).path("challengeId").asText())
                .put("code",DELIVERED_CODE.get()).toString(),null);
        assertEquals(200,login.statusCode(),login.body());
        String token=json.readTree(login.body()).path("accessCredential").asText();

        for (var period : java.util.List.of(
            "MENARCHE","PLANNING","PREGNANCY","POSTPARTUM","PERIMENOPAUSE","MENOPAUSE"
        )) {
            var start=postWithKey("/api/v1/flow-instances",
                json.createObjectNode().put("flowType","PERIOD_ONBOARDING")
                    .put("period",period).toString(),token,
                "start-"+period+"-"+UUID.randomUUID());
            assertEquals(200,start.statusCode(),period+": "+start.body());
            var state=json.readTree(start.body());
            String instanceId=state.path("instanceId").asText();
            String root="/api/v1/flow-instances/"+instanceId;
            int definitionVersion=state.path("definitionVersion").asInt();
            int steps=0;
            while (state.path("currentStep").isObject() && steps<150) {
                String field=state.path("currentStep").path("fieldId").asText();
                var body=json.createObjectNode()
                    .put("expectedDefinitionVersion",definitionVersion)
                    .put("expectedRevision",state.path("revision").asLong())
                    .put("mode","SUBMIT");
                answerValue(body,state.path("currentStep"),"no");
                var request=HttpRequest.newBuilder(URI.create(
                    "http://127.0.0.1:"+port+root+"/answers/"+field))
                    .header("Content-Type","application/json")
                    .header("Authorization","Bearer "+token)
                    .header("Idempotency-Key","period-answer-"+period+"-"+steps+"-"+UUID.randomUUID())
                    .PUT(HttpRequest.BodyPublishers.ofString(body.toString())).build();
                var response=client.send(request,HttpResponse.BodyHandlers.ofString());
                assertEquals(200,response.statusCode(),period+" field="+field+" "+response.body());
                var next=json.readTree(response.body());
                assertTrue(next.path("revision").asLong()>state.path("revision").asLong(),period);
                state=next;
                steps++;
            }
            assertTrue(steps>0 && steps<150,period+" flow must terminate within 150 steps");
            assertFalse(state.path("currentStep").isObject(),period+" no step remains");

            var completed=postWithKey(root+"/complete",
                json.createObjectNode().put("expectedDefinitionVersion",definitionVersion)
                    .put("expectedRevision",state.path("revision").asLong()).toString(),
                token,"complete-"+period+"-"+UUID.randomUUID());
            assertEquals(200,completed.statusCode(),period+": "+completed.body());
            assertTrue(json.readTree(completed.body()).path("completed").asBoolean(),period);
            var recovered=get(root+"/result",token);
            assertEquals(200,recovered.statusCode(),period+": "+recovered.body());
            assertTrue(json.readTree(recovered.body()).path("completed").asBoolean(),period);
            assertEquals(instanceId,json.readTree(recovered.body())
                .path("instanceId").asText(),period);
        }
    }

    /**
     * ONB-API-01 / MOMNA-1332: every code in contracts/onboarding-mobile-mapping.json is a value the field
     * registry accepts, with the registry's data type, exclusive options and group choices. A code the server
     * changes fails here instead of in the app.
     */
    @Test
    void theAppMappingCodesAreTheRegistryCodes() throws Exception {
        var mapping=json.readTree(java.nio.file.Files.readString(
            java.nio.file.Path.of("contracts/onboarding-mobile-mapping.json")));
        int checked=0;
        for (var flow : mapping.path("flows")) {
            for (var entry : flow.path("screens")) {
                String field=entry.path("fieldId").asText();
                var row=jdbc.queryForMap("SELECT data_type, validation_schema::text AS schema "
                    +"FROM canonical_field_definitions WHERE field_id = ?",field);
                assertEquals(row.get("data_type"),entry.path("dataType").asText(),field);
                var schema=json.readTree(String.valueOf(row.get("schema")));
                var allowed=new java.util.HashSet<String>();
                schema.path("allowedValues").forEach(v->allowed.add(v.asText()));
                schema.path("allowedKeys").forEach(v->allowed.add(v.asText()));
                for (var option : entry.path("options")) {
                    assertTrue(allowed.isEmpty() || allowed.contains(option.path("code").asText()),
                        field+" has no code "+option);
                    checked++;
                }
                if (entry.has("exclusiveOptions")) {
                    assertEquals(schema.path("exclusiveOptions"),entry.path("exclusiveOptions"),field);
                }
                for (var group : entry.path("groups")) {
                    var choices=schema.path("valuesByKey").path(group.path("key").asText());
                    for (var choice : group.path("choices")) {
                        assertTrue(choices.toString().contains("\""+choice.path("code").asText()+"\""),field+" "+group);
                    }
                }
            }
        }
        assertTrue(checked>1500,"options checked: "+checked);
    }

    /**
     * Design 270-8891 (postpartum v6, V39): without a birth date the onboarding asks the months since birth on a
     * wheel (less than a month, 1-11 months). The answer may be skipped; either way the onboarding completes.
     */
    @Test
    void withoutABirthDateThePostpartumOnboardingAsksTheMonthsAndCompletes() throws Exception {
        String email="postpartum-months-"+UUID.randomUUID()+"@example.test";
        DELIVERED_CODE.set(null);
        var challenge=post("/api/v1/auth/email/challenges",
            json.createObjectNode().put("email",email).toString(),null);
        assertEquals(202,challenge.statusCode(),challenge.body());
        var login=post("/api/v1/auth/email/complete",json.createObjectNode().put("email",email)
            .put("challengeId",json.readTree(challenge.body()).path("challengeId").asText())
            .put("code",DELIVERED_CODE.get()).toString(),null);
        assertEquals(200,login.statusCode(),login.body());
        String token=json.readTree(login.body()).path("accessCredential").asText();
        var started=postWithKey("/api/v1/flow-instances",json.createObjectNode().put("flowType","PERIOD_ONBOARDING")
            .put("period","POSTPARTUM").toString(),token,"months-start-"+UUID.randomUUID());
        assertEquals(200,started.statusCode(),started.body());
        var state=json.readTree(started.body());
        String root="/api/v1/flow-instances/"+state.path("instanceId").asText();
        int version=state.path("definitionVersion").asInt();
        assertEquals(6,version);
        assertEquals("onboarding.postpartum.birth_date",state.path("currentStep").path("fieldId").asText());

        var skipped=postWithKey(root+"/steps/"+state.path("currentStep").path("stepId").asText()+"/skip",
            json.createObjectNode().put("expectedDefinitionVersion",version)
                .put("expectedRevision",state.path("revision").asLong()).toString(),token,"months-skip-"+UUID.randomUUID());
        assertEquals(200,skipped.statusCode(),skipped.body());
        state=json.readTree(skipped.body());
        var step=state.path("currentStep");
        assertEquals("onboarding.postpartum.time_since_birth_approx",step.path("fieldId").asText(),state.toString());
        assertEquals("[\"less_than_month\",\"month_1\",\"month_2\",\"month_3\",\"month_4\",\"month_5\",\"month_6\","
            +"\"month_7\",\"month_8\",\"month_9\",\"month_10\",\"month_11\"]",step.path("options").toString());
        assertTrue(step.path("skippable").asBoolean(),step.toString());
        assertTrue(step.path("changeBeforeComplete").isMissingNode()||step.path("changeBeforeComplete").isNull(),
            "nothing on the wheel sends the user back: "+step);

        var codes=java.util.Map.of("onboarding.postpartum.time_since_birth_approx","month_2");
        for (int n=0; state.path("currentStep").isObject() && n<60; n++) {
            state=routerAnswer(token,root,version,state,codes,"SUBMIT");
        }
        var completed=postWithKey(root+"/complete",json.createObjectNode().put("expectedDefinitionVersion",version)
            .put("expectedRevision",state.path("revision").asLong()).toString(),token,"months-done-"+UUID.randomUUID());
        assertEquals(200,completed.statusCode(),completed.body());
    }

    /** Router v2 (design): «I recently gave birth» routes to postpartum without a time-range question. */
    @Test
    void theRouterSendsARecentBirthToPostpartumWithoutATimeRange() throws Exception {
        String email="router-recent-birth-"+UUID.randomUUID()+"@example.test";
        DELIVERED_CODE.set(null);
        var challenge=post("/api/v1/auth/email/challenges",
            json.createObjectNode().put("email",email).toString(),null);
        assertEquals(202,challenge.statusCode(),challenge.body());
        var login=post("/api/v1/auth/email/complete",json.createObjectNode().put("email",email)
            .put("challengeId",json.readTree(challenge.body()).path("challengeId").asText())
            .put("code",DELIVERED_CODE.get()).toString(),null);
        assertEquals(200,login.statusCode(),login.body());
        String token=json.readTree(login.body()).path("accessCredential").asText();
        var started=postWithKey("/api/v1/flow-instances",
            json.createObjectNode().put("flowType","LIFECYCLE_ROUTER").toString(),token,"birth-start-"+UUID.randomUUID());
        assertEquals(200,started.statusCode(),started.body());
        var state=json.readTree(started.body());
        String root="/api/v1/flow-instances/"+state.path("instanceId").asText();
        int version=state.path("definitionVersion").asInt();
        assertEquals(3,version,"router v3 (MOMNA-1361) asks the birth year only");
        var codes=java.util.Map.of(
            "onboarding.router.menarche_status","more_than_two_years",
            "onboarding.router.current_situation","recent_birth");
        var asked=new java.util.ArrayList<String>();
        for (int n=0; state.path("currentStep").isObject() && n<20; n++) {
            asked.add(state.path("currentStep").path("fieldId").asText());
            state=routerAnswer(token,root,version,state,codes,"SUBMIT");
        }
        assertTrue(asked.contains("onboarding.router.current_situation"),asked.toString());
        assertTrue(asked.stream().noneMatch(x->x.startsWith("onboarding.router.postpartum_")),asked.toString());
        var completed=postWithKey(root+"/complete",json.createObjectNode().put("expectedDefinitionVersion",version)
            .put("expectedRevision",state.path("revision").asLong()).toString(),token,"birth-done-"+UUID.randomUUID());
        assertEquals(200,completed.statusCode(),completed.body());
        var confirmed=postWithKey(root+"/router/confirm","{}",token,"birth-confirm-"+UUID.randomUUID());
        assertEquals(200,confirmed.statusCode(),confirmed.body());
        assertEquals("POSTPARTUM",json.readTree(confirmed.body()).path("selectedPeriod").asText());
    }

    /** Answers the router's current step, with the given code for the named fields. */
    private com.fasterxml.jackson.databind.JsonNode routerAnswer(String token, String root, int version,
            com.fasterxml.jackson.databind.JsonNode state, java.util.Map<String,String> codes, String mode)
            throws Exception {
        String field=state.path("currentStep").path("fieldId").asText();
        var body=json.createObjectNode().put("expectedDefinitionVersion",version)
            .put("expectedRevision",state.path("revision").asLong()).put("mode",mode);
        answerValue(body,state.path("currentStep"),codes.getOrDefault(field,"no"));
        var response=client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+root+"/answers/"+field))
            .header("Content-Type","application/json").header("Authorization","Bearer "+token)
            .header("Idempotency-Key","mistake-"+UUID.randomUUID())
            .PUT(HttpRequest.BodyPublishers.ofString(body.toString())).build(),HttpResponse.BodyHandlers.ofString());
        assertEquals(200,response.statusCode(),field+" "+response.body());
        return json.readTree(response.body());
    }

    /**
     * MOMNA-990 branch A, Product decision 26.11.2026: «I selected this by mistake, I'm not pregnant» cannot end the
     * router. The user goes back and changes the situation answer, the pregnancy answer is dropped, and the router
     * then completes on the new choice.
     */
    @Test
    void aPregnancyChosenByMistakeMustBeChangedBeforeTheRouterCompletes() throws Exception {
        String email="router-mistake-"+UUID.randomUUID()+"@example.test";
        DELIVERED_CODE.set(null);
        var challenge=post("/api/v1/auth/email/challenges",
            json.createObjectNode().put("email",email).toString(),null);
        assertEquals(202,challenge.statusCode(),challenge.body());
        var login=post("/api/v1/auth/email/complete",json.createObjectNode().put("email",email)
            .put("challengeId",json.readTree(challenge.body()).path("challengeId").asText())
            .put("code",DELIVERED_CODE.get()).toString(),null);
        assertEquals(200,login.statusCode(),login.body());
        String token=json.readTree(login.body()).path("accessCredential").asText();
        var started=postWithKey("/api/v1/flow-instances",
            json.createObjectNode().put("flowType","LIFECYCLE_ROUTER").toString(),token,"mistake-start-"+UUID.randomUUID());
        assertEquals(200,started.statusCode(),started.body());
        var state=json.readTree(started.body());
        String root="/api/v1/flow-instances/"+state.path("instanceId").asText();
        int version=state.path("definitionVersion").asInt();
        var codes=java.util.Map.of(
            "onboarding.router.menarche_status","more_than_two_years",
            "onboarding.router.current_situation","pregnant",
            "onboarding.router.pregnancy_status","not_pregnant");
        for (int n=0; state.path("currentStep").isObject() && n<20; n++) {
            state=routerAnswer(token,root,version,state,codes,"SUBMIT");
        }
        var refused=postWithKey(root+"/complete",json.createObjectNode().put("expectedDefinitionVersion",version)
            .put("expectedRevision",state.path("revision").asLong()).toString(),token,"mistake-complete-"+UUID.randomUUID());
        assertEquals(409,refused.statusCode(),refused.body());
        assertEquals("FLOW_INVALID_TRANSITION",json.readTree(refused.body()).path("code").asText());

        // Back to the situation question: the app changes it, and the pregnancy answer no longer applies.
        for (int n=0; n<10 && !"onboarding.router.current_situation".equals(state.path("currentStep").path("fieldId").asText()); n++) {
            var back=postWithKey(root+"/actions/BACK",json.createObjectNode().put("expectedDefinitionVersion",version)
                .put("expectedRevision",state.path("revision").asLong()).toString(),token,"mistake-back-"+UUID.randomUUID());
            assertEquals(200,back.statusCode(),back.body());
            state=json.readTree(back.body());
        }
        assertEquals("onboarding.router.current_situation",state.path("currentStep").path("fieldId").asText(),state.toString());
        state=routerAnswer(token,root,version,state,java.util.Map.of("onboarding.router.current_situation","cycle_tracking"),"CHANGE");
        assertTrue(state.path("invalidatedFieldIds").toString().contains("onboarding.router.pregnancy_status"),state.toString());
        for (int n=0; state.path("currentStep").isObject() && n<20; n++) {
            state=routerAnswer(token,root,version,state,codes,"SUBMIT");
        }
        var completed=postWithKey(root+"/complete",json.createObjectNode().put("expectedDefinitionVersion",version)
            .put("expectedRevision",state.path("revision").asLong()).toString(),token,"mistake-done-"+UUID.randomUUID());
        assertEquals(200,completed.statusCode(),completed.body());
        var confirmed=postWithKey(root+"/router/confirm","{}",token,"mistake-confirm-"+UUID.randomUUID());
        assertEquals(200,confirmed.statusCode(),confirmed.body());
        assertEquals("CYCLE",json.readTree(confirmed.body()).path("selectedPeriod").asText());
    }

    /**
     * Stateful Menarche journey: sign-in -> lifecycle router -> automatic
     * MENARCHE selection -> period onboarding -> persisted result -> check-in.
     */
    @Test
    void menarcheRouterOnboardingAndCheckinEndToEnd() throws Exception {
        String email="menarche-e2e-"+UUID.randomUUID()+"@example.test";
        DELIVERED_CODE.set(null);
        var challenge=post("/api/v1/auth/email/challenges",
            json.createObjectNode().put("email",email).toString(),null);
        assertEquals(202,challenge.statusCode(),challenge.body());
        var login=post("/api/v1/auth/email/complete",json.createObjectNode()
            .put("email",email)
            .put("challengeId",json.readTree(challenge.body()).path("challengeId").asText())
            .put("code",DELIVERED_CODE.get()).toString(),null);
        assertEquals(200,login.statusCode(),login.body());
        var credential=json.readTree(login.body());
        String token=credential.path("accessCredential").asText();
        String authSessionId=credential.path("session").path("sessionId").asText();
        String userId=authSessions.findById(authSessionId).orElseThrow().getUserId();

        var start=postWithKey("/api/v1/flow-instances",
            json.createObjectNode().put("flowType","LIFECYCLE_ROUTER").toString(),
            token,"menarche-router-"+UUID.randomUUID());
        assertEquals(200,start.statusCode(),start.body());
        JsonNode state=json.readTree(start.body());
        String routerId=state.path("instanceId").asText();
        String routerPath="/api/v1/flow-instances/"+routerId;
        int routerVersion=state.path("definitionVersion").asInt();
        int n=0;
        while(state.path("currentStep").isObject() && n<40) {
            String field=state.path("currentStep").path("fieldId").asText();
            String choice=field.equals("onboarding.router.menarche_status")
                ? "not_started" : "no";
            var payload=json.createObjectNode()
                .put("expectedDefinitionVersion",routerVersion)
                .put("expectedRevision",state.path("revision").asLong())
                .put("mode","SUBMIT");
            answerValue(payload,state.path("currentStep"),choice);
            var request=HttpRequest.newBuilder(URI.create(
                "http://127.0.0.1:"+port+routerPath+"/answers/"+field))
                .header("Content-Type","application/json")
                .header("Authorization","Bearer "+token)
                .header("Idempotency-Key","router-field-"+n+"-"+UUID.randomUUID())
                .PUT(HttpRequest.BodyPublishers.ofString(payload.toString())).build();
            var response=client.send(request,HttpResponse.BodyHandlers.ofString());
            assertEquals(200,response.statusCode(),field+": "+response.body());
            state=json.readTree(response.body());n++;
        }
        assertTrue(n>=4 && n<40,"Router must reach a terminal step");
        assertFalse(state.path("currentStep").isObject());
        var completed=postWithKey(routerPath+"/complete",
            json.createObjectNode()
                .put("expectedDefinitionVersion",routerVersion)
                .put("expectedRevision",state.path("revision").asLong()).toString(),
            token,"finish-router-"+UUID.randomUUID());
        assertEquals(200,completed.statusCode(),completed.body());
        String confirmKey="confirm-menarche-"+UUID.randomUUID();
        var confirmed=postWithKey(routerPath+"/router/confirm","{}",token,confirmKey);
        assertEquals(200,confirmed.statusCode(),confirmed.body());
        var confirmation=json.readTree(confirmed.body());
        assertEquals("MENARCHE",confirmation.path("selectedPeriod").asText(),
            confirmed.body());
        assertFalse(confirmation.path("selectedManually").asBoolean());
        JsonNode flow=confirmation.path("periodFlow");
        String onboardingId=flow.path("instanceId").asText();
        assertFalse(onboardingId.isBlank());
        String onboardingPath="/api/v1/flow-instances/"+onboardingId;
        int definitionVersion=flow.path("definitionVersion").asInt();

        var early=postWithKey(onboardingPath+"/complete",json.createObjectNode()
            .put("expectedDefinitionVersion",definitionVersion)
            .put("expectedRevision",flow.path("revision").asLong()).toString(),
            token,"premature-menarche-"+UUID.randomUUID());
        assertEquals(409,early.statusCode(),early.body());

        int answered=0;
        while(flow.path("currentStep").isObject() && answered<100) {
            String field=flow.path("currentStep").path("fieldId").asText();
            var payload=json.createObjectNode()
                .put("expectedDefinitionVersion",definitionVersion)
                .put("expectedRevision",flow.path("revision").asLong())
                .put("mode","SUBMIT");
            answerValue(payload,flow.path("currentStep"),"no");
            var request=HttpRequest.newBuilder(URI.create(
                "http://127.0.0.1:"+port+onboardingPath+"/answers/"+field))
                .header("Content-Type","application/json")
                .header("Authorization","Bearer "+token)
                .header("Idempotency-Key","menarche-answer-"+answered+"-"+UUID.randomUUID())
                .PUT(HttpRequest.BodyPublishers.ofString(payload.toString())).build();
            var response=client.send(request,HttpResponse.BodyHandlers.ofString());
            assertEquals(200,response.statusCode(),field+": "+response.body());
            flow=json.readTree(response.body());answered++;
        }
        assertTrue(answered>=12 && answered<100,
            "Menarche onboarding must traverse its actual active screens");
        assertFalse(flow.path("currentStep").isObject());
        var finishOnboarding=postWithKey(onboardingPath+"/complete",
            json.createObjectNode()
                .put("expectedDefinitionVersion",definitionVersion)
                .put("expectedRevision",flow.path("revision").asLong()).toString(),
            token,"finish-menarche-"+UUID.randomUUID());
        assertEquals(200,finishOnboarding.statusCode(),finishOnboarding.body());
        var persisted=get(onboardingPath+"/result",token);
        assertEquals(200,persisted.statusCode(),persisted.body());
        assertTrue(json.readTree(persisted.body()).path("completed").asBoolean());
        assertEquals(answered,json.readTree(persisted.body()).path("answers").size());

        var lifecycle=get("/api/v1/me/lifecycle",token);
        assertEquals(200,lifecycle.statusCode(),lifecycle.body());
        assertTrue(lifecycle.body().contains("MENARCHE"),lifecycle.body());
        // MOMNA-1361: the router's birth year (13) is in the profile; nothing 18+ is asked or shown.
        var me=get("/api/v1/me/profile",token);
        assertEquals(200,me.statusCode(),me.body());
        assertEquals(java.time.LocalDate.now(ZoneOffset.UTC).getYear()-13,
            json.readTree(me.body()).path("birthYear").asInt(),me.body());
        assertFalse(json.readTree(persisted.body()).path("answers").has("onboarding.menarche.sex_active"),
            "no 18+ question for a 13-year-old");
        // Check-in must use the period confirmed by the router, not CYCLE.
        // The router's confirmation created the profile with the birth year; localize that profile.
        var profile=userProfiles.findById(userId).orElseGet(()->new UserProfileEntity(userId,Instant.now()));
        profile.updateLocalization("en","en-US","US","UTC",Instant.now());
        userProfiles.saveAndFlush(profile);
        var calendarSettings=get("/api/v1/medical-safety/calendar/settings",token);
        assertEquals(200,calendarSettings.statusCode(),calendarSettings.body());
        assertFalse(json.readTree(calendarSettings.body()).path("afterSexToggle").asBoolean(),calendarSettings.body());
        var teenSignal=postWithKey("/api/v1/medical-safety/calendar/signals",
            json.createObjectNode().put("signal","POSTCOITAL_BLEED").toString(),token,"teen-cal-"+UUID.randomUUID());
        assertEquals(422,teenSignal.statusCode(),teenSignal.body());
        var today=get("/api/v1/check-in/today",token);
        assertEquals(200,today.statusCode(),today.body());
        assertEquals("MENARCHE",json.readTree(today.body())
            .path("lifecyclePeriod").asText());
        String phase=LocalTime.now(ZoneOffset.UTC).isBefore(LocalTime.NOON)
            ? "MORNING" : "EVENING";
        var begin=postWithKey("/api/v1/check-in/sessions",
            json.createObjectNode().put("phase",phase).toString(),token,
            "menarche-checkin-"+UUID.randomUUID());
        assertEquals(201,begin.statusCode(),begin.body());
        var session=json.readTree(begin.body());
        assertEquals("DRAFT",session.path("status").asText());
        assertEquals("MENARCHE",session.path("lifecyclePeriodAtTime").asText());
        String sessionPath="/api/v1/check-in/sessions/"+
            session.path("sessionId").asText();
        String item=session.path("items").get(0).path("itemCode").asText();
        var change=json.createObjectNode()
            .put("expectedRevision",session.path("revision").asLong());
        change.putArray("answerChanges").addObject()
            .put("itemCode",item).put("value",1);
        var partial=patchWithKey(sessionPath,change.toString(),token,
            "menarche-partial-"+UUID.randomUUID());
        assertEquals(200,partial.statusCode(),partial.body());
        var partialState=json.readTree(partial.body());
        assertEquals("PARTIAL",partialState.path("status").asText());
        var stale=patchWithKey(sessionPath,change.toString(),token,
            "menarche-stale-"+UUID.randomUUID());
        assertEquals(409,stale.statusCode(),stale.body());
        var finishCheckin=postWithKey(sessionPath+"/submit",
            json.createObjectNode()
                .put("expectedRevision",partialState.path("revision").asLong())
                .toString(),token,"menarche-submit-"+UUID.randomUUID());
        assertEquals(200,finishCheckin.statusCode(),finishCheckin.body());
        assertEquals("SUBMITTED",json.readTree(finishCheckin.body())
            .path("session").path("status").asText());
        var saved=get(sessionPath,token);
        assertEquals(200,saved.statusCode(),saved.body());
        assertEquals("SUBMITTED",json.readTree(saved.body()).path("status").asText());
    }

    @Test
    void menarcheOnboardingConditionalBranchesFromRouter() throws Exception {
        for (String onset : java.util.List.of("very_recent", "within_two_years")) {
            String email="mn-"+onset.replace("_","")+"-"+UUID.randomUUID()+"@example.test";
            DELIVERED_CODE.set(null);
            var challenge=post("/api/v1/auth/email/challenges",
                json.createObjectNode().put("email",email).toString(),null);
            assertEquals(202,challenge.statusCode(),challenge.body());
            var login=post("/api/v1/auth/email/complete",
                json.createObjectNode().put("email",email)
                    .put("challengeId",json.readTree(challenge.body()).path("challengeId").asText())
                    .put("code",DELIVERED_CODE.get()).toString(),null);
            assertEquals(200,login.statusCode(),login.body());
            String token=json.readTree(login.body()).path("accessCredential").asText();
            var started=postWithKey("/api/v1/flow-instances",
                json.createObjectNode().put("flowType","LIFECYCLE_ROUTER").toString(),
                token,"onset-router-"+UUID.randomUUID());
            assertEquals(200,started.statusCode(),started.body());
            var router=json.readTree(started.body());
            String root="/api/v1/flow-instances/"+router.path("instanceId").asText();
            int v=router.path("definitionVersion").asInt();
            for (int count=0;router.path("currentStep").isObject() && count<40;count++) {
                String field=router.path("currentStep").path("fieldId").asText();
                var data=json.createObjectNode().put("mode","SUBMIT")
                    .put("expectedDefinitionVersion",v)
                    .put("expectedRevision",router.path("revision").asLong());
                answerValue(data,router.path("currentStep"),
                    field.equals("onboarding.router.menarche_status") ? onset : "no");
                var request=HttpRequest.newBuilder(URI.create(
                    "http://127.0.0.1:"+port+root+"/answers/"+field))
                    .header("Content-Type","application/json")
                    .header("Authorization","Bearer "+token)
                    .header("Idempotency-Key","router-"+count+"-"+UUID.randomUUID())
                    .PUT(HttpRequest.BodyPublishers.ofString(data.toString())).build();
                var response=client.send(request,HttpResponse.BodyHandlers.ofString());
                assertEquals(200,response.statusCode(),field+" "+response.body());
                router=json.readTree(response.body());
            }
            assertFalse(router.path("currentStep").isObject(),onset);
            var completed=postWithKey(root+"/complete",json.createObjectNode()
                .put("expectedDefinitionVersion",v)
                .put("expectedRevision",router.path("revision").asLong()).toString(),
                token,"router-complete-"+UUID.randomUUID());
            assertEquals(200,completed.statusCode(),completed.body());
            var confirmation=postWithKey(root+"/router/confirm","{}",token,
                "router-confirm-"+UUID.randomUUID());
            assertEquals(200,confirmation.statusCode(),confirmation.body());
            var result=json.readTree(confirmation.body());
            assertEquals("MENARCHE",result.path("selectedPeriod").asText(),onset);
            var period=result.path("periodFlow");
            String periodRoot="/api/v1/flow-instances/"+period.path("instanceId").asText();
            int version=period.path("definitionVersion").asInt();
            var visited=new java.util.LinkedHashSet<String>();
            int count=0;
            while(period.path("currentStep").isObject() && count<60) {
                String field=period.path("currentStep").path("fieldId").asText();
                visited.add(field);
                var data=json.createObjectNode().put("mode","SUBMIT")
                    .put("expectedDefinitionVersion",version)
                    .put("expectedRevision",period.path("revision").asLong());
                answerValue(data,period.path("currentStep"),"no");
                var request=HttpRequest.newBuilder(URI.create(
                    "http://127.0.0.1:"+port+periodRoot+"/answers/"+field))
                    .header("Content-Type","application/json")
                    .header("Authorization","Bearer "+token)
                    .header("Idempotency-Key","period-"+count+"-"+UUID.randomUUID())
                    .PUT(HttpRequest.BodyPublishers.ofString(data.toString())).build();
                var response=client.send(request,HttpResponse.BodyHandlers.ofString());
                assertEquals(200,response.statusCode(),field+" "+response.body());
                period=json.readTree(response.body());
                count++;
            }
            assertTrue(count>12 && count<60,onset+" count="+count);
            assertTrue(visited.contains("onboarding.menarche.first_experience"),
                "First experience must appear for "+onset+"; visited "+visited);
            assertTrue(visited.contains("onboarding.menarche.last_period"),
                "Last period must appear for "+onset+"; visited "+visited);
            assertFalse(visited.contains("onboarding.menarche.first_period_worry"),
                "First-period worry belongs to not_started, not "+onset);
            assertEquals("very_recent".equals(onset),
                visited.contains("onboarding.menarche.changes"),
                "Changes must be shown only for very_recent here");
        }
    }

    @Test
    void menarcheOnboardingBackChangeSkipResumeAndReplayOverHttp() throws Exception {
        String email="mn-nav-"+UUID.randomUUID()+"@example.test";
        DELIVERED_CODE.set(null);
        var challenge=post("/api/v1/auth/email/challenges",
            json.createObjectNode().put("email",email).toString(),null);
        assertEquals(202,challenge.statusCode(),challenge.body());
        var login=post("/api/v1/auth/email/complete",
            json.createObjectNode().put("email",email)
                .put("challengeId",json.readTree(challenge.body()).path("challengeId").asText())
                .put("code",DELIVERED_CODE.get()).toString(),null);
        assertEquals(200,login.statusCode(),login.body());
        String token=json.readTree(login.body()).path("accessCredential").asText();

        var started=postWithKey("/api/v1/flow-instances",
            json.createObjectNode().put("flowType","PERIOD_ONBOARDING")
                .put("period","MENARCHE").toString(),token,"mn-start-"+UUID.randomUUID());
        assertEquals(200,started.statusCode(),started.body());
        var state=json.readTree(started.body());
        String root="/api/v1/flow-instances/"+state.path("instanceId").asText();
        int version=state.path("definitionVersion").asInt();
        String first=state.path("currentStep").path("fieldId").asText();
        assertEquals("onboarding.menarche.goal",first);

        var firstBody=json.createObjectNode().put("mode","SUBMIT")
            .put("expectedDefinitionVersion",version)
            .put("expectedRevision",state.path("revision").asLong());
        answerValue(firstBody,state.path("currentStep"),"no");
        String key="mn-answer-"+UUID.randomUUID();
        var firstResponse=client.send(HttpRequest.newBuilder(
            URI.create("http://127.0.0.1:"+port+root+"/answers/"+first))
            .header("Content-Type","application/json").header("Authorization","Bearer "+token)
            .header("Idempotency-Key",key)
            .PUT(HttpRequest.BodyPublishers.ofString(firstBody.toString())).build(),
            HttpResponse.BodyHandlers.ofString());
        assertEquals(200,firstResponse.statusCode(),firstResponse.body());
        var afterFirst=json.readTree(firstResponse.body());
        assertTrue(afterFirst.path("revision").asLong()>state.path("revision").asLong());

        var replay=client.send(HttpRequest.newBuilder(
            URI.create("http://127.0.0.1:"+port+root+"/answers/"+first))
            .header("Content-Type","application/json").header("Authorization","Bearer "+token)
            .header("Idempotency-Key",key)
            .PUT(HttpRequest.BodyPublishers.ofString(firstBody.toString())).build(),
            HttpResponse.BodyHandlers.ofString());
        assertEquals(200,replay.statusCode(),replay.body());
        assertTrue(json.readTree(replay.body()).path("idempotentReplay").asBoolean());

        var stale=client.send(HttpRequest.newBuilder(
            URI.create("http://127.0.0.1:"+port+root+"/answers/"+first))
            .header("Content-Type","application/json").header("Authorization","Bearer "+token)
            .header("Idempotency-Key","mn-stale-"+UUID.randomUUID())
            .PUT(HttpRequest.BodyPublishers.ofString(firstBody.toString())).build(),
            HttpResponse.BodyHandlers.ofString());
        assertEquals(409,stale.statusCode(),stale.body());

        var back=postWithKey(root+"/actions/BACK",json.createObjectNode()
            .put("expectedDefinitionVersion",version)
            .put("expectedRevision",afterFirst.path("revision").asLong()).toString(),
            token,"mn-back-"+UUID.randomUUID());
        assertEquals(200,back.statusCode(),back.body());
        var backState=json.readTree(back.body());
        assertEquals(first,backState.path("currentStep").path("fieldId").asText());

        var changedBody=json.createObjectNode().put("mode","CHANGE")
            .put("expectedDefinitionVersion",version)
            .put("expectedRevision",backState.path("revision").asLong());
        var changedValue=answerValue(changedBody,backState.path("currentStep"),
            backState.path("currentStep").path("options").get(1).asText());
        var changed=client.send(HttpRequest.newBuilder(
            URI.create("http://127.0.0.1:"+port+root+"/answers/"+first))
            .header("Content-Type","application/json").header("Authorization","Bearer "+token)
            .header("Idempotency-Key","mn-change-"+UUID.randomUUID())
            .PUT(HttpRequest.BodyPublishers.ofString(changedBody.toString())).build(),
            HttpResponse.BodyHandlers.ofString());
        assertEquals(200,changed.statusCode(),changed.body());
        var changedState=json.readTree(changed.body());
        var resumed=get(root,token);
        assertEquals(200,resumed.statusCode(),resumed.body());
        assertEquals(changedState.path("revision").asLong(),
            json.readTree(resumed.body()).path("revision").asLong());
        var result=get(root+"/result",token);
        assertEquals(200,result.statusCode(),result.body());
        assertEquals(changedValue,json.readTree(result.body()).path("answers")
            .path(first).path("value"));

        var nextStep=changedState.path("currentStep");
        assertTrue(nextStep.isObject(),changed.body());
        var skip=postWithKey(root+"/steps/"+nextStep.path("stepId").asText()+"/skip",
            json.createObjectNode().put("expectedDefinitionVersion",version)
                .put("expectedRevision",changedState.path("revision").asLong()).toString(),
            token,"mn-skip-"+UUID.randomUUID());
        assertEquals(200,skip.statusCode(),skip.body());
        assertTrue(json.readTree(skip.body()).path("revision").asLong()
            > changedState.path("revision").asLong());
    }

    @Test
    void menarcheMorningAndEveningCheckinEachPersistAndFinalizeOverHttp() throws Exception {
        for (String phase : java.util.List.of("MORNING", "EVENING")) {
            String email="mn-check-"+phase.toLowerCase()+"-"+UUID.randomUUID()+"@example.test";
            DELIVERED_CODE.set(null);
            var challenge=post("/api/v1/auth/email/challenges",
                json.createObjectNode().put("email",email).toString(),null);
            assertEquals(202,challenge.statusCode(),challenge.body());
            var login=post("/api/v1/auth/email/complete",json.createObjectNode()
                .put("email",email)
                .put("challengeId",json.readTree(challenge.body()).path("challengeId").asText())
                .put("code",DELIVERED_CODE.get()).toString(),null);
            assertEquals(200,login.statusCode(),login.body());
            var credential=json.readTree(login.body());
            String token=credential.path("accessCredential").asText();
            String authSessionId=credential.path("session").path("sessionId").asText();
            String userId=authSessions.findById(authSessionId).orElseThrow().getUserId();

            // Offset makes the requested phase OPEN independent of CI runner hour.
            int targetHour=phase.equals("MORNING") ? 6 : 18;
            int utcHour=java.time.ZonedDateTime.now(ZoneOffset.UTC).getHour();
            int hours=targetHour-utcHour;
            if(hours>11) hours-=24;
            if(hours< -12) hours+=24;
            String timezone=ZoneOffset.ofHours(hours).getId();
            var profile=new UserProfileEntity(userId,Instant.now());
            profile.updateLocalization("en","en-US","US",timezone,Instant.now());
            userProfiles.saveAndFlush(profile);
            lifecycleHistory.saveAndFlush(new LifecyclePeriodHistoryEntity(
                UUID.randomUUID().toString(),userId,LifecyclePeriod.MENARCHE,
                null,Instant.now().minusSeconds(86400),null,
                "menarche-http-fixture",1.0,true
            ));

            var today=get("/api/v1/check-in/today",token);
            assertEquals(200,today.statusCode(),phase+" "+today.body());
            assertEquals("MENARCHE",json.readTree(today.body())
                .path("lifecyclePeriod").asText());

            var start=postWithKey("/api/v1/check-in/sessions",
                json.createObjectNode().put("phase",phase).toString(),token,
                "start-"+phase+"-"+UUID.randomUUID());
            assertEquals(201,start.statusCode(),phase+" "+start.body());
            var state=json.readTree(start.body());
            assertEquals("DRAFT",state.path("status").asText());
            assertEquals(phase,state.path("phase").asText());
            assertEquals("MENARCHE",state.path("lifecyclePeriodAtTime").asText());
            String root="/api/v1/check-in/sessions/"+state.path("sessionId").asText();
            String item=state.path("items").get(0).path("itemCode").asText();
            assertFalse(item.isBlank());

            var change=json.createObjectNode()
                .put("expectedRevision",state.path("revision").asLong());
            change.putArray("answerChanges").addObject()
                .put("itemCode",item).put("value",1);
            var partial=patchWithKey(root,change.toString(),token,
                "answer-"+phase+"-"+UUID.randomUUID());
            assertEquals(200,partial.statusCode(),phase+" "+partial.body());
            var changed=json.readTree(partial.body());
            assertEquals("PARTIAL",changed.path("status").asText());
            var remove=json.createObjectNode()
                .put("expectedRevision",changed.path("revision").asLong());
            remove.putArray("answerChanges").addObject()
                .put("itemCode",item).putNull("value");
            var backToDraft=patchWithKey(root,remove.toString(),token,
                "remove-"+phase+"-"+UUID.randomUUID());
            assertEquals(200,backToDraft.statusCode(),phase+" "+backToDraft.body());
            assertEquals("DRAFT",json.readTree(backToDraft.body()).path("status").asText());

            var answerAgain=json.createObjectNode().put("expectedRevision",
                json.readTree(backToDraft.body()).path("revision").asLong());
            answerAgain.putArray("answerChanges").addObject()
                .put("itemCode",item).put("value",2);
            var second=patchWithKey(root,answerAgain.toString(),token,
                "again-"+phase+"-"+UUID.randomUUID());
            assertEquals(200,second.statusCode(),phase+" "+second.body());

            String submitKey="submit-"+phase+"-"+UUID.randomUUID();
            String submitBody=json.createObjectNode().put("expectedRevision",
                json.readTree(second.body()).path("revision").asLong()).toString();
            var submit=postWithKey(root+"/submit",submitBody,token,submitKey);
            assertEquals(200,submit.statusCode(),phase+" "+submit.body());
            assertEquals("SUBMITTED",json.readTree(submit.body())
                .path("session").path("status").asText());
            var replay=postWithKey(root+"/submit",submitBody,token,submitKey);
            assertEquals(200,replay.statusCode(),phase+" "+replay.body());
            assertEquals("SUBMITTED",json.readTree(replay.body())
                .path("session").path("status").asText());
            var saved=get(root,token);
            assertEquals(200,saved.statusCode(),phase+" "+saved.body());
            assertEquals("SUBMITTED",json.readTree(saved.body()).path("status").asText());
        }
    }

    @Test
    void menarcheRepeatedOnboardingAndFinalizedCheckinRejectMutations() throws Exception {
        String email="mn-repeat-"+UUID.randomUUID()+"@example.test";
        DELIVERED_CODE.set(null);
        var challenge=post("/api/v1/auth/email/challenges",
            json.createObjectNode().put("email",email).toString(),null);
        assertEquals(202,challenge.statusCode(),challenge.body());
        var login=post("/api/v1/auth/email/complete",json.createObjectNode()
            .put("email",email)
            .put("challengeId",json.readTree(challenge.body()).path("challengeId").asText())
            .put("code",DELIVERED_CODE.get()).toString(),null);
        assertEquals(200,login.statusCode(),login.body());
        var creds=json.readTree(login.body());
        String token=creds.path("accessCredential").asText();
        String userId=authSessions.findById(creds.path("session").path("sessionId").asText())
            .orElseThrow().getUserId();

        String goalSent=null;
        for(int iteration=0;iteration<2;iteration++) {
            var start=postWithKey("/api/v1/flow-instances",
                json.createObjectNode().put("flowType","PERIOD_ONBOARDING")
                    .put("period","MENARCHE").toString(),token,
                "menarche-repeat-"+iteration+"-"+UUID.randomUUID());
            assertEquals(200,start.statusCode(),start.body());
            var state=json.readTree(start.body());
            String root="/api/v1/flow-instances/"+state.path("instanceId").asText();
            int version=state.path("definitionVersion").asInt();
            int n=0;
            while(state.path("currentStep").isObject() && n<100) {
                String field=state.path("currentStep").path("fieldId").asText();
                var answer=json.createObjectNode().put("mode","SUBMIT")
                    .put("expectedDefinitionVersion",version)
                    .put("expectedRevision",state.path("revision").asLong());
                var stepOptions=state.path("currentStep").path("options");
                var sent=answerValue(answer,state.path("currentStep"),
                    stepOptions.size()>1 ? stepOptions.get(iteration).asText() : iteration==0 ? "no" : "yes");
                if (field.equals("onboarding.menarche.goal")) goalSent=sent.toString();
                var response=client.send(HttpRequest.newBuilder(URI.create(
                    "http://127.0.0.1:"+port+root+"/answers/"+field))
                    .header("Content-Type","application/json")
                    .header("Authorization","Bearer "+token)
                    .header("Idempotency-Key","repeat-answer-"+n+"-"+UUID.randomUUID())
                    .PUT(HttpRequest.BodyPublishers.ofString(answer.toString())).build(),
                    HttpResponse.BodyHandlers.ofString());
                assertEquals(200,response.statusCode(),response.body());
                state=json.readTree(response.body());n++;
            }
            assertTrue(n>=12 && n<100);
            var completed=postWithKey(root+"/complete",
                json.createObjectNode().put("expectedDefinitionVersion",version)
                    .put("expectedRevision",state.path("revision").asLong()).toString(),
                token,"repeat-complete-"+UUID.randomUUID());
            assertEquals(200,completed.statusCode(),completed.body());
            assertTrue(json.readTree(completed.body()).path("completed").asBoolean());
            var persisted=get(root+"/result",token);
            assertEquals(200,persisted.statusCode(),persisted.body());
            assertEquals(goalSent,json.readTree(persisted.body())
                .path("answers").path("onboarding.menarche.goal")
                .path("value").toString());
            var afterCompletion=client.send(HttpRequest.newBuilder(URI.create(
                "http://127.0.0.1:"+port+root+"/answers/onboarding.menarche.goal"))
                .header("Content-Type","application/json")
                .header("Authorization","Bearer "+token)
                .header("Idempotency-Key","late-change-"+UUID.randomUUID())
                .PUT(HttpRequest.BodyPublishers.ofString(json.createObjectNode()
                    .put("mode","CHANGE")
                    .put("expectedDefinitionVersion",version)
                    .put("expectedRevision",state.path("revision").asLong())
                    .set("value",json.createObjectNode().put("kind","ENUM")
                        .put("value","another")).toString())).build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(409,afterCompletion.statusCode(),afterCompletion.body());
        }

        var profile=new UserProfileEntity(userId,Instant.now());
        profile.updateLocalization("en","en-US","US","UTC",Instant.now());
        userProfiles.saveAndFlush(profile);
        lifecycleHistory.saveAndFlush(new LifecyclePeriodHistoryEntity(
            UUID.randomUUID().toString(),userId,LifecyclePeriod.MENARCHE,
            null,Instant.now().minusSeconds(86400),null,
            "menarche-negative-test",1.0,true));
        var phase=LocalTime.now(ZoneOffset.UTC).isBefore(LocalTime.NOON)
            ? "MORNING" : "EVENING";
        var startedCheckin=postWithKey("/api/v1/check-in/sessions",
            json.createObjectNode().put("phase",phase).toString(),token,
            "negative-checkin-"+UUID.randomUUID());
        assertEquals(201,startedCheckin.statusCode(),startedCheckin.body());
        var session=json.readTree(startedCheckin.body());
        String path="/api/v1/check-in/sessions/"+session.path("sessionId").asText();
        var submitted=postWithKey(path+"/submit",json.createObjectNode()
            .put("expectedRevision",session.path("revision").asLong()).toString(),
            token,"negative-submit-"+UUID.randomUUID());
        assertEquals(200,submitted.statusCode(),submitted.body());
        var mutation=json.createObjectNode().put("expectedRevision",
            json.readTree(submitted.body()).path("session").path("revision").asLong());
        mutation.putArray("answerChanges").addObject()
            .put("itemCode",session.path("items").get(0).path("itemCode").asText())
            .put("value",1);
        var forbidden=patchWithKey(path,mutation.toString(),token,
            "negative-patch-"+UUID.randomUUID());
        assertEquals(409,forbidden.statusCode(),forbidden.body());
    }

    @Test
    void menarcheChangingConditionInvalidatesPreviouslyAnsweredBranch() throws Exception {
        String email="mn-condition-"+UUID.randomUUID()+"@example.test";
        DELIVERED_CODE.set(null);
        var challenge=post("/api/v1/auth/email/challenges",
            json.createObjectNode().put("email",email).toString(),null);
        assertEquals(202,challenge.statusCode(),challenge.body());
        var login=post("/api/v1/auth/email/complete",json.createObjectNode()
            .put("email",email)
            .put("challengeId",json.readTree(challenge.body()).path("challengeId").asText())
            .put("code",DELIVERED_CODE.get()).toString(),null);
        assertEquals(200,login.statusCode(),login.body());
        String token=json.readTree(login.body()).path("accessCredential").asText();
        var started=postWithKey("/api/v1/flow-instances",
            json.createObjectNode().put("flowType","PERIOD_ONBOARDING")
                .put("period","MENARCHE").toString(),token,"condition-start-"+UUID.randomUUID());
        assertEquals(200,started.statusCode(),started.body());
        var flow=json.readTree(started.body());
        String root="/api/v1/flow-instances/"+flow.path("instanceId").asText();
        int version=flow.path("definitionVersion").asInt();
        String relationship="onboarding.menarche.relationship";
        String safety="onboarding.menarche.relationship_safety";
        var visited=new java.util.HashSet<String>();
        int count=0;
        while(flow.path("currentStep").isObject() && count<100) {
            String field=flow.path("currentStep").path("fieldId").asText();
            visited.add(field);
            var answer=json.createObjectNode().put("mode","SUBMIT")
                .put("expectedDefinitionVersion",version)
                .put("expectedRevision",flow.path("revision").asLong());
            answerValue(answer,flow.path("currentStep"),field.equals(relationship)?"yes":"no");
            var response=client.send(HttpRequest.newBuilder(URI.create(
                "http://127.0.0.1:"+port+root+"/answers/"+field))
                .header("Content-Type","application/json")
                .header("Authorization","Bearer "+token)
                .header("Idempotency-Key","condition-answer-"+count+"-"+UUID.randomUUID())
                .PUT(HttpRequest.BodyPublishers.ofString(answer.toString())).build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(200,response.statusCode(),field+": "+response.body());
            flow=json.readTree(response.body());
            count++;
        }
        assertTrue(visited.contains(relationship),"Relationship question not shown");
        assertTrue(visited.contains(safety),"Relationship safety branch not activated");
        var before=get(root+"/result",token);
        assertEquals(200,before.statusCode(),before.body());
        assertTrue(json.readTree(before.body()).path("answers").has(safety));

        var changed=json.createObjectNode().put("mode","CHANGE")
            .put("expectedDefinitionVersion",version)
            .put("expectedRevision",flow.path("revision").asLong());
        answerValue(changed,flow.path("currentStep"),"no");
        var response=client.send(HttpRequest.newBuilder(URI.create(
            "http://127.0.0.1:"+port+root+"/answers/"+relationship))
            .header("Content-Type","application/json")
            .header("Authorization","Bearer "+token)
            .header("Idempotency-Key","condition-change-"+UUID.randomUUID())
            .PUT(HttpRequest.BodyPublishers.ofString(changed.toString())).build(),
            HttpResponse.BodyHandlers.ofString());
        assertEquals(200,response.statusCode(),response.body());
        var revised=json.readTree(response.body());
        assertTrue(revised.path("invalidatedFieldIds").toString().contains(safety),
            revised.toString());
        var after=get(root+"/result",token);
        assertEquals(200,after.statusCode(),after.body());
        var answers=json.readTree(after.body()).path("answers");
        assertFalse(answers.has(safety),"Stale hidden safety answer was retained");
        assertEquals("no",answers.path(relationship).path("value").asText());
    }

    @Test
    void menarcheExpiredSessionAutoFinalizesThroughAuthenticatedHttpAndRejectsEdits() throws Exception {
        String email="mn-auto-"+UUID.randomUUID()+"@example.test";
        DELIVERED_CODE.set(null);
        var challenge=post("/api/v1/auth/email/challenges",
            json.createObjectNode().put("email",email).toString(),null);
        assertEquals(202,challenge.statusCode(),challenge.body());
        var login=post("/api/v1/auth/email/complete",json.createObjectNode()
            .put("email",email)
            .put("challengeId",json.readTree(challenge.body()).path("challengeId").asText())
            .put("code",DELIVERED_CODE.get()).toString(),null);
        assertEquals(200,login.statusCode(),login.body());
        var credentials=json.readTree(login.body());
        String token=credentials.path("accessCredential").asText();
        String userId=authSessions.findById(credentials.path("session")
            .path("sessionId").asText()).orElseThrow().getUserId();

        userProfiles.saveAndFlush(new UserProfileEntity(userId, Instant.now()));
        // Set up a genuinely expired persisted Menarche session. The only
        // test seam is the clock-dependent fixture; every behavior is HTTP.
        var now=Instant.now();
        var entity=new CheckinSessionEntity(
            UUID.randomUUID().toString(),userId,CheckinPhase.MORNING,
            java.time.LocalDate.of(2026,10,9),"MENARCHE",null,"UTC",3,"weighted-v3",
            java.util.List.of("mood"),
            now.minusSeconds(7200),now.minusSeconds(3600),now.minusSeconds(7100));
        checkinSessions.saveAndFlush(entity);
        String path="/api/v1/check-in/sessions/"+entity.getSessionId();
        var expired=get(path,token);
        assertEquals(200,expired.statusCode(),expired.body());
        var data=json.readTree(expired.body());
        assertEquals("AUTO_FINALIZED",data.path("status").asText(),expired.body());
        assertEquals("WINDOW_CLOSED",data.path("finalizationReason").asText());
        assertFalse(data.path("finalizedAt").isNull());

        var second=get(path,token);
        assertEquals(200,second.statusCode(),second.body());
        assertEquals("AUTO_FINALIZED",json.readTree(second.body()).path("status").asText());
        assertEquals(data.path("revision").asLong(),
            json.readTree(second.body()).path("revision").asLong(),
            "Auto-finalization must be idempotent on repeat GET");
        var edit=json.createObjectNode()
            .put("expectedRevision",data.path("revision").asLong());
        edit.putArray("answerChanges").addObject()
            .put("itemCode","mood").put("value",1);
        var rejected=patchWithKey(path,edit.toString(),token,
            "expired-edit-"+UUID.randomUUID());
        assertEquals(409,rejected.statusCode(),rejected.body());
    }

    @Test
    void menarcheExpiredCheckinAutoFinalizesOnHttpReadAndRejectsFurtherChanges() throws Exception {
        String email="mn-expired-"+UUID.randomUUID()+"@example.test";
        DELIVERED_CODE.set(null);
        var challenge=post("/api/v1/auth/email/challenges",
            json.createObjectNode().put("email",email).toString(),null);
        assertEquals(202,challenge.statusCode(),challenge.body());
        var login=post("/api/v1/auth/email/complete",json.createObjectNode()
            .put("email",email)
            .put("challengeId",json.readTree(challenge.body()).path("challengeId").asText())
            .put("code",DELIVERED_CODE.get()).toString(),null);
        assertEquals(200,login.statusCode(),login.body());
        var credential=json.readTree(login.body());
        String token=credential.path("accessCredential").asText();
        String userId=authSessions.findById(credential.path("session")
            .path("sessionId").asText()).orElseThrow().getUserId();
        var profile=new UserProfileEntity(userId,Instant.now());
        profile.updateLocalization("en","en-US","US","UTC",Instant.now());
        userProfiles.saveAndFlush(profile);
        lifecycleHistory.saveAndFlush(new LifecyclePeriodHistoryEntity(
            UUID.randomUUID().toString(),userId,LifecyclePeriod.MENARCHE,
            null,Instant.now().minusSeconds(86400),null,"expired-window-e2e",1.0,true));
        String phase=LocalTime.now(ZoneOffset.UTC).isBefore(LocalTime.NOON)
            ? "MORNING" : "EVENING";
        var start=postWithKey("/api/v1/check-in/sessions",
            json.createObjectNode().put("phase",phase).toString(),token,
            "expiring-start-"+UUID.randomUUID());
        assertEquals(201,start.statusCode(),start.body());
        var state=json.readTree(start.body());
        String sessionId=state.path("sessionId").asText();
        String root="/api/v1/check-in/sessions/"+sessionId;
        assertEquals("DRAFT",state.path("status").asText());

        // Simulate clock passing the immutable session window through PostgreSQL,
        // then exercise the real public HTTP API rather than invoking a service.
        jdbc.update("UPDATE checkin_sessions SET window_closes_at = ? WHERE session_id = ?",
            java.sql.Timestamp.from(Instant.now().minusSeconds(30)),sessionId);
        var todayAfterExpiry=get("/api/v1/check-in/today",token);
        assertEquals(200,todayAfterExpiry.statusCode(),todayAfterExpiry.body());
        var phaseStatus="";
        for(var dayPhase : json.readTree(todayAfterExpiry.body()).path("phases")) {
            if(phase.equals(dayPhase.path("phase").asText())) {
                phaseStatus=dayPhase.path("sessionStatus").asText();
                break;
            }
        }
        assertEquals("AUTO_FINALIZED",phaseStatus,
            "First Today access after window closure must finalize existing session");
        var observed=get(root,token);
        assertEquals(200,observed.statusCode(),observed.body());
        var finalized=json.readTree(observed.body());
        assertEquals("AUTO_FINALIZED",finalized.path("status").asText());
        assertEquals("WINDOW_CLOSED",finalized.path("finalizationReason").asText());
        assertTrue(finalized.path("finalizedAt").isTextual());
        var repeat=get(root,token);
        assertEquals(200,repeat.statusCode(),repeat.body());
        assertEquals(finalized.path("revision").asLong(),
            json.readTree(repeat.body()).path("revision").asLong(),
            "Repeated reads must not finalize twice");
        var mutation=json.createObjectNode()
            .put("expectedRevision",finalized.path("revision").asLong());
        mutation.putArray("answerChanges").addObject()
            .put("itemCode",state.path("items").get(0).path("itemCode").asText())
            .put("value",1);
        var denied=patchWithKey(root,mutation.toString(),token,
            "expired-answer-"+UUID.randomUUID());
        assertEquals(409,denied.statusCode(),denied.body());
        var submit=postWithKey(root+"/submit",json.createObjectNode()
            .put("expectedRevision",finalized.path("revision").asLong()).toString(),
            token,"expired-submit-"+UUID.randomUUID());
        assertEquals(409,submit.statusCode(),submit.body());
    }

    @Test
    void menarcheExpiredSessionAutoFinalizesWhenStartOrResumeIsRepeated() throws Exception {
        String email="mn-resume-expired-"+UUID.randomUUID()+"@example.test";
        DELIVERED_CODE.set(null);
        var challenge=post("/api/v1/auth/email/challenges",
            json.createObjectNode().put("email",email).toString(),null);
        assertEquals(202,challenge.statusCode(),challenge.body());
        var login=post("/api/v1/auth/email/complete",json.createObjectNode()
            .put("email",email)
            .put("challengeId",json.readTree(challenge.body()).path("challengeId").asText())
            .put("code",DELIVERED_CODE.get()).toString(),null);
        assertEquals(200,login.statusCode(),login.body());
        var credentials=json.readTree(login.body());
        String token=credentials.path("accessCredential").asText();
        String userId=authSessions.findById(credentials.path("session")
            .path("sessionId").asText()).orElseThrow().getUserId();
        var profile=new UserProfileEntity(userId,Instant.now());
        profile.updateLocalization("en","en-US","US","UTC",Instant.now());
        userProfiles.saveAndFlush(profile);
        lifecycleHistory.saveAndFlush(new LifecyclePeriodHistoryEntity(
            UUID.randomUUID().toString(),userId,LifecyclePeriod.MENARCHE,
            null,Instant.now().minusSeconds(86400),null,"resume-expiry-e2e",1.0,true));
        String phase=LocalTime.now(ZoneOffset.UTC).isBefore(LocalTime.NOON)
            ? "MORNING" : "EVENING";
        String request=json.createObjectNode().put("phase",phase).toString();
        var first=postWithKey("/api/v1/check-in/sessions",request,token,
            "resume-first-"+UUID.randomUUID());
        assertEquals(201,first.statusCode(),first.body());
        var state=json.readTree(first.body());
        assertEquals("DRAFT",state.path("status").asText());
        jdbc.update("UPDATE checkin_sessions SET window_closes_at = ? WHERE session_id = ?",
            java.sql.Timestamp.from(Instant.now().minusSeconds(30)),
            state.path("sessionId").asText());
        var resumed=postWithKey("/api/v1/check-in/sessions",request,token,
            "resume-after-close-"+UUID.randomUUID());
        assertEquals(200,resumed.statusCode(),resumed.body());
        var finalized=json.readTree(resumed.body());
        assertEquals(state.path("sessionId").asText(),finalized.path("sessionId").asText());
        assertEquals("AUTO_FINALIZED",finalized.path("status").asText());
        assertEquals("WINDOW_CLOSED",finalized.path("finalizationReason").asText());
        var repeat=postWithKey("/api/v1/check-in/sessions",request,token,
            "resume-again-"+UUID.randomUUID());
        assertEquals(200,repeat.statusCode(),repeat.body());
        assertEquals(finalized.path("revision").asLong(),
            json.readTree(repeat.body()).path("revision").asLong());
    }


    @Test
    void menarcheRepeatedStartCannotBypassIdempotencyFingerprintConflict() throws Exception {
        String email="mn-idempotency-"+UUID.randomUUID()+"@example.test";
        DELIVERED_CODE.set(null);
        var challenge=post("/api/v1/auth/email/challenges",
            json.createObjectNode().put("email",email).toString(),null);
        assertEquals(202,challenge.statusCode(),challenge.body());
        var login=post("/api/v1/auth/email/complete",json.createObjectNode()
            .put("email",email)
            .put("challengeId",json.readTree(challenge.body()).path("challengeId").asText())
            .put("code",DELIVERED_CODE.get()).toString(),null);
        assertEquals(200,login.statusCode(),login.body());
        var credentials=json.readTree(login.body());
        String token=credentials.path("accessCredential").asText();
        String userId=authSessions.findById(credentials.path("session")
            .path("sessionId").asText()).orElseThrow().getUserId();
        var profile=new UserProfileEntity(userId,Instant.now());
        profile.updateLocalization("en","en-US","US","UTC",Instant.now());
        userProfiles.saveAndFlush(profile);
        lifecycleHistory.saveAndFlush(new LifecyclePeriodHistoryEntity(
            UUID.randomUUID().toString(),userId,LifecyclePeriod.MENARCHE,
            null,Instant.now().minusSeconds(86400),null,"idempotency-e2e",1.0,true));
        String phase=LocalTime.now(ZoneOffset.UTC).isBefore(LocalTime.NOON)
            ? "MORNING" : "EVENING";
        String other=phase.equals("MORNING")?"EVENING":"MORNING";
        String key="menarche-idempotency-"+UUID.randomUUID();
        var first=postWithKey("/api/v1/check-in/sessions",
            json.createObjectNode().put("phase",phase).toString(),token,key);
        assertEquals(201,first.statusCode(),first.body());
        var same=postWithKey("/api/v1/check-in/sessions",
            json.createObjectNode().put("phase",phase).toString(),token,key);
        assertEquals(200,same.statusCode(),same.body());
        assertEquals(json.readTree(first.body()).path("sessionId").asText(),
            json.readTree(same.body()).path("sessionId").asText());
        jdbc.update("UPDATE checkin_sessions SET window_closes_at = ? WHERE session_id = ?",
            java.sql.Timestamp.from(Instant.now().minusSeconds(30)),
            json.readTree(first.body()).path("sessionId").asText());
        var expiredReplay=postWithKey("/api/v1/check-in/sessions",
            json.createObjectNode().put("phase",phase).toString(),token,key);
        assertEquals(200,expiredReplay.statusCode(),expiredReplay.body());
        assertEquals("AUTO_FINALIZED",
            json.readTree(expiredReplay.body()).path("status").asText());
        var repeatAfterExpiry=postWithKey("/api/v1/check-in/sessions",
            json.createObjectNode().put("phase",phase).toString(),token,key);
        assertEquals(200,repeatAfterExpiry.statusCode(),repeatAfterExpiry.body());
        assertEquals(json.readTree(expiredReplay.body()).path("revision").asLong(),
            json.readTree(repeatAfterExpiry.body()).path("revision").asLong());
        var conflict=postWithKey("/api/v1/check-in/sessions",
            json.createObjectNode().put("phase",other).toString(),token,key);
        assertEquals(409,conflict.statusCode(),conflict.body());
    }


    private record MorningCheckin(String token, String root, com.fasterxml.jackson.databind.JsonNode initial) {}

    /** Signs a new user in, places them in a local morning, and starts a MORNING check-in. */
    private MorningCheckin startMorningCheckin(LifecyclePeriod period, String label) throws Exception {
        String email=label+"-"+UUID.randomUUID()+"@example.test";
        DELIVERED_CODE.set(null);
        var challenge=post("/api/v1/auth/email/challenges",
            json.createObjectNode().put("email",email).toString(),null);
        assertEquals(202,challenge.statusCode(),challenge.body());
        var login=post("/api/v1/auth/email/complete",json.createObjectNode()
            .put("email",email)
            .put("challengeId",json.readTree(challenge.body()).path("challengeId").asText())
            .put("code",DELIVERED_CODE.get()).toString(),null);
        assertEquals(200,login.statusCode(),login.body());
        var credentials=json.readTree(login.body());
        String token=credentials.path("accessCredential").asText();
        String userId=authSessions.findById(credentials.path("session")
            .path("sessionId").asText()).orElseThrow().getUserId();
        var profile=new UserProfileEntity(userId,Instant.now());
        // A fixed-offset timezone where local time is in the morning window,
        // independently of when the CI runner executes.
        String tz=LocalTime.now(ZoneOffset.ofHours(2)).isBefore(LocalTime.NOON)
            ? "Etc/GMT-2" : "Etc/GMT+10";
        profile.updateLocalization("en","en-US","US",tz,Instant.now());
        userProfiles.saveAndFlush(profile);
        lifecycleHistory.saveAndFlush(new LifecyclePeriodHistoryEntity(
            UUID.randomUUID().toString(),userId,period,
            null,Instant.now().minusSeconds(86400),null,label,1.0,true));
        var created=postWithKey("/api/v1/check-in/sessions",
            json.createObjectNode().put("phase","MORNING").toString(),
            token,label+"-start-"+UUID.randomUUID());
        assertEquals(201,created.statusCode(),created.body());
        var initial=json.readTree(created.body());
        return new MorningCheckin(token,
            "/api/v1/check-in/sessions/"+initial.path("sessionId").asText(),initial);
    }

    /** Answers every item of the session with the same value. */
    private com.fasterxml.jackson.databind.JsonNode answerAll(MorningCheckin checkin, int value)
            throws Exception {
        var payload=json.createObjectNode().put("expectedRevision",
            checkin.initial().path("revision").asLong());
        var changes=payload.putArray("answerChanges");
        for (var item : checkin.initial().path("items")) {
            changes.addObject().put("itemCode",item.path("itemCode").asText()).put("value",value);
        }
        var answered=patchWithKey(checkin.root(),payload.toString(),checkin.token(),
            "answer-all-"+UUID.randomUUID());
        assertEquals(200,answered.statusCode(),answered.body());
        return json.readTree(answered.body());
    }


    /**
     * A valid answer for the current step (ONB-API-01): the preferred code when the field allows it, else a
     * neutral code of the field ("no", "prefer_not_to_say", "not_sure", "none"), else its first one. Dates,
     * numbers and texts get a value inside the field's range.
     */
    private com.fasterxml.jackson.databind.JsonNode answerValue(com.fasterxml.jackson.databind.node.ObjectNode body,
            com.fasterxml.jackson.databind.JsonNode step, String preferred) {
        var value=body.putObject("value");
        String type=step.path("dataType").asText(null);
        var options=new java.util.ArrayList<String>();
        for (var o : step.path("options")) options.add(o.asText());
        String choice=preferred;
        if (!options.isEmpty() && !options.contains(preferred)) {
            choice=java.util.stream.Stream.of("no","prefer_not_to_say","not_sure","none")
                .filter(options::contains).findFirst().orElse(options.get(0));
        }
        if ("OBJECT".equals(type)) {
            value.put("kind","OBJECT");
            if (step.path("requiredKeys").isArray()) {
                var keyed=value.putObject("value");
                for (var key : step.path("requiredKeys")) {
                    var choices=step.path("valuesByKey").path(key.asText());
                    if (choices.isArray() && !choices.isEmpty()) keyed.put(key.asText(),choices.get(0).asText());
                    else keyed.put(key.asText(),true);
                }
            } else if (step.path("perChild").asBoolean()) {
                value.putObject("value").put("1",choice);
            } else {
                value.putArray("value").add(choice);
            }
        } else if ("DATE".equals(type)) {
            String field=step.path("fieldId").asText();
            var today=java.time.LocalDate.now(java.time.ZoneOffset.UTC);
            var date=field.equals("profile.birth_date") ? today.minusYears(13)
                : field.endsWith("birth_date") ? today.minusDays(30) : today;
            value.put("kind","DATE").put("value",date.toString());
        } else if ("NUMBER".equals(type)) {
            // Router v3 (MOMNA-1361): the birth year of a 13-year-old.
            int number=step.path("fieldId").asText().equals("profile.birth_year")
                ? java.time.LocalDate.now(java.time.ZoneOffset.UTC).getYear()-13 : 1;
            value.put("kind","NUMBER").put("value",number);
        } else if ("TEXT".equals(type)) {
            String field=step.path("fieldId").asText();
            value.put("kind","TEXT").put("value",field.equals("profile.country_region") ? "US" : "text");
        } else {
            value.put("kind","ENUM").put("value",choice);
        }
        return value.path("value");
    }

    private HttpResponse<String> safetyAction(MorningCheckin checkin, String routeId, String action,
            com.fasterxml.jackson.databind.node.ObjectNode body, String key) throws Exception {
        return postWithKey(checkin.root()+"/safety/"+routeId+"/"+action,body.toString(),checkin.token(),key);
    }

    private HttpResponse<String> answerFact(MorningCheckin checkin, long revision, String routeId, String factCode,
            String answer, String key) throws Exception {
        return safetyAction(checkin,routeId,"answers",json.createObjectNode().put("expectedRevision",revision)
            .put("factCode",factCode).put("answer",answer),key);
    }

    private static com.fasterxml.jackson.databind.JsonNode route(com.fasterxml.jackson.databind.JsonNode session,
            String routeId) {
        for (var route : session.path("safety").path("routes")) {
            if (routeId.equals(route.path("routeId").asText())) return route;
        }
        return null;
    }

    private static java.util.Set<String> routeIds(com.fasterxml.jackson.databind.JsonNode session) {
        var ids=new java.util.TreeSet<String>();
        for (var route : session.path("safety").path("routes")) ids.add(route.path("routeId").asText());
        return ids;
    }

    /** Answers every open question of every route the same way (QM as one checklist, BP1 as 110/70). */
    private com.fasterxml.jackson.databind.JsonNode answerOpenRoutes(MorningCheckin checkin,
            com.fasterxml.jackson.databind.JsonNode session, String answer) throws Exception {
        for (int guard=0; guard<80; guard++) {
            com.fasterxml.jackson.databind.JsonNode open=null;
            for (var route : session.path("safety").path("routes")) {
                if ("QUESTION".equals(route.path("state").asText())) { open=route; break; }
            }
            if (open==null) return session;
            long revision=session.path("revision").asLong();
            String routeId=open.path("routeId").asText();
            HttpResponse<String> response;
            if ("QM".equals(open.path("screenCode").asText())) {
                response=safetyAction(checkin,routeId,"checklist",json.createObjectNode()
                    .put("expectedRevision",revision).put("mode","NO".equals(answer) ? "NONE" : "UNSURE"),
                    "qm-"+UUID.randomUUID());
            } else if ("BP_READING".equals(open.path("nextFactCode").asText())) {
                response=safetyAction(checkin,routeId,"blood-pressure",json.createObjectNode()
                    .put("expectedRevision",revision).put("systolic",110).put("diastolic",70),
                    "bp-"+UUID.randomUUID());
            } else {
                response=answerFact(checkin,revision,routeId,open.path("nextFactCode").asText(),answer,
                    "fact-"+UUID.randomUUID());
            }
            assertEquals(200,response.statusCode(),routeId+" "+response.body());
            session=json.readTree(response.body());
        }
        throw new AssertionError("safety routes never completed: "+session.path("safety"));
    }

    /** The v2.2 routes (MOMNA-1145 D12) every item at state 2 opens; PP2 opens R18 only at 1. */
    private static final java.util.Map<String,String> ROUTE_OF_ITEM=java.util.Map.ofEntries(
        java.util.Map.entry("M2","R24"),java.util.Map.entry("M3","R1"),java.util.Map.entry("M4","R2"),
        java.util.Map.entry("M5","R3"),java.util.Map.entry("C4","R4"),java.util.Map.entry("T5","R28"),
        java.util.Map.entry("P3","R27"),java.util.Map.entry("P5","R10"),java.util.Map.entry("P19","R10"),
        java.util.Map.entry("P6","R5"),java.util.Map.entry("P7","R6"),java.util.Map.entry("P8","R7"),
        java.util.Map.entry("P9","R8"),java.util.Map.entry("P16","R9"),java.util.Map.entry("PP4","R11"),
        java.util.Map.entry("PP5","R12"),java.util.Map.entry("PP6","R13"),java.util.Map.entry("PP7","R14"),
        java.util.Map.entry("PP8","R15"),java.util.Map.entry("PP14","R16"),java.util.Map.entry("PP19","R17"),
        java.util.Map.entry("PP18","R18"),java.util.Map.entry("PM2","R19"),java.util.Map.entry("PM9","R19"),
        java.util.Map.entry("PM3","R20"),java.util.Map.entry("PM12","R21"),java.util.Map.entry("MN3","R22"),
        java.util.Map.entry("MN13","R22"),java.util.Map.entry("MN8","R23"));

    private static java.util.Set<String> expectedRoutes(com.fasterxml.jackson.databind.JsonNode session) {
        var ids=new java.util.TreeSet<String>();
        for (var item : session.path("items")) {
            var route=ROUTE_OF_ITEM.get(item.path("itemCode").asText());
            if (route!=null) ids.add(route);
        }
        return ids;
    }

    /**
     * MOMNA-1145 v2.2 over HTTP: every bound item at state 2 opens its route; questions are answered fact by
     * fact, only the current one, under the session revision; an open question blocks submit.
     */
    @Test
    void checkinSafetyAsksFactByFactAndBlocksSubmitOverHttp() throws Exception {
        var checkin=startMorningCheckin(LifecyclePeriod.MENARCHE,"safety-lock");
        var blocked=answerAll(checkin,2);
        var safety=blocked.path("safety");
        assertTrue(safety.path("blocking").asBoolean(),blocked.toString());
        assertEquals("CLARIFICATION_REQUIRED",safety.path("state").asText());
        assertEquals("UNKNOWN",safety.path("severity").asText(),"an open question is not yet a decision");
        assertEquals("medical-safety-v2.3:medical-safety-rules-v2.3",safety.path("decisionVersion").asText());
        assertEquals("[\"ANSWER_SAFETY\"]",safety.path("allowedActions").toString());
        assertEquals(expectedRoutes(blocked),routeIds(blocked));
        var r1=route(blocked,"R1");
        assertEquals("MENARCHE_HEADACHE",r1.path("routeCode").asText());
        assertEquals("QUESTION",r1.path("state").asText());
        assertEquals("F_THUNDERCLAP_HEADACHE",r1.path("nextFactCode").asText());
        assertEquals("medical-safety-v2.3",r1.path("catalogVersion").asText());
        var actions=blocked.path("allowedActions").toString();
        assertTrue(actions.contains("ANSWER_SAFETY"),actions);
        assertTrue(actions.contains("EDIT_ANSWERS"),actions);
        assertFalse(actions.contains("SUBMIT"),actions);
        long revision=blocked.path("revision").asLong();

        var submit=postWithKey(checkin.root()+"/submit",json.createObjectNode()
            .put("expectedRevision",revision).toString(),checkin.token(),"lock-submit-"+UUID.randomUUID());
        assertEquals(409,submit.statusCode(),submit.body());
        assertEquals("SAFETY_CLARIFICATION_REQUIRED",json.readTree(submit.body()).path("code").asText());

        var notCurrent=answerFact(checkin,revision,"R1","F_VISION_CHANGE","NO","lock-nc-"+UUID.randomUUID());
        assertEquals(409,notCurrent.statusCode(),notCurrent.body());
        assertEquals("SAFETY_FACT_NOT_CURRENT",json.readTree(notCurrent.body()).path("code").asText());
        var notOpened=answerFact(checkin,revision,"R10","F_FLUID_LEAK","NO","lock-no-"+UUID.randomUUID());
        assertEquals(409,notOpened.statusCode(),notOpened.body());
        assertEquals("SAFETY_ROUTE_NOT_CURRENT",json.readTree(notOpened.body()).path("code").asText());
        var stale=answerFact(checkin,revision+1,"R1","F_THUNDERCLAP_HEADACHE","NO","lock-stale-"+UUID.randomUUID());
        assertEquals(409,stale.statusCode(),stale.body());
        assertEquals("STALE_REVISION",json.readTree(stale.body()).path("code").asText());
        var invalid=answerFact(checkin,revision,"R1","F_THUNDERCLAP_HEADACHE","MAYBE","lock-invalid-"+UUID.randomUUID());
        assertEquals(422,invalid.statusCode(),invalid.body());
        assertEquals("SAFETY_VALUE_INVALID",json.readTree(invalid.body()).path("code").asText());
        assertEquals(revision,json.readTree(get(checkin.root(),checkin.token()).body()).path("revision").asLong());

        var resolved=answerOpenRoutes(checkin,blocked,"NO");
        var resolvedSafety=resolved.path("safety");
        assertEquals("RESOLVED",resolvedSafety.path("state").asText());
        assertEquals("NONE",resolvedSafety.path("severity").asText(),"nothing found is no medical decision");
        assertFalse(resolvedSafety.path("blocking").asBoolean());
        for (var route : resolvedSafety.path("routes")) {
            assertEquals("NOT_REPORTED",route.path("disposition").asText(),route.toString());
        }
        assertTrue(resolved.path("allowedActions").toString().contains("SUBMIT"));

        var submitted=postWithKey(checkin.root()+"/submit",json.createObjectNode()
            .put("expectedRevision",resolved.path("revision").asLong()).toString(),
            checkin.token(),"lock-submit-ok-"+UUID.randomUUID());
        assertEquals(200,submitted.statusCode(),submitted.body());
        assertEquals("SUBMITTED",json.readTree(submitted.body()).path("session").path("status").asText());
    }

    /** D13 P19 opens R10 without any score; an urgent YES ends the route; the answer replays idempotently. */
    @Test
    void anUrgentFactEndsTheRouteAndReplaysOverHttp() throws Exception {
        var checkin=startMorningCheckin(LifecyclePeriod.PREGNANCY,"safety-urgent");
        var change=json.createObjectNode().put("expectedRevision",checkin.initial().path("revision").asLong());
        change.putArray("answerChanges").addObject().put("itemCode","P19").put("value",2);
        var opened=json.readTree(patchWithKey(checkin.root(),change.toString(),checkin.token(),
            "p19-"+UUID.randomUUID()).body());
        assertEquals(java.util.Set.of("R10"),routeIds(opened),opened.path("safety").toString());
        assertEquals("F_FLUID_LEAK",route(opened,"R10").path("nextFactCode").asText());
        long revision=opened.path("revision").asLong();

        String key="safety-urgent-"+UUID.randomUUID();
        var answered=answerFact(checkin,revision,"R10","F_FLUID_LEAK","YES",key);
        assertEquals(200,answered.statusCode(),answered.body());
        var finalState=json.readTree(answered.body());
        var safety=finalState.path("safety");
        assertEquals("RESOLVED",safety.path("state").asText());
        assertEquals("PREGNANCY_PRETERM_LABOR",safety.path("routeCode").asText());
        assertEquals("HIGH",safety.path("severity").asText());
        assertEquals("[\"CONTACT_MATERNITY\"]",safety.path("allowedActions").toString());
        assertEquals("OB1",route(finalState,"R10").path("screenCode").asText());
        assertFalse(safety.path("blocking").asBoolean());

        var replay=answerFact(checkin,revision,"R10","F_FLUID_LEAK","YES",key);
        assertEquals(200,replay.statusCode(),replay.body());
        assertEquals(finalState.path("revision").asLong(),json.readTree(replay.body()).path("revision").asLong());
        var conflict=answerFact(checkin,revision,"R10","F_FLUID_LEAK","NO",key);
        assertEquals(409,conflict.statusCode(),conflict.body());
        assertEquals("IDEMPOTENCY_CONFLICT",json.readTree(conflict.body()).path("code").asText());
        var changed=answerFact(checkin,finalState.path("revision").asLong(),"R10","F_FLUID_LEAK","NO",
            "safety-after-"+UUID.randomUUID());
        assertEquals(409,changed.statusCode(),changed.body());
        assertEquals("SAFETY_ROUTE_COMPLETED",json.readTree(changed.body()).path("code").asText());

        var revised=safetyAction(checkin,"R10","revise",json.createObjectNode()
            .put("expectedRevision",finalState.path("revision").asLong()).put("factCode","F_FLUID_LEAK")
            .put("answer","NO"),"safety-revise-"+UUID.randomUUID());
        assertEquals(200,revised.statusCode(),revised.body());
        assertEquals("QUESTION",route(json.readTree(revised.body()),"R10").path("state").asText(),
            "a correction asks the questions the YES had made unnecessary");
        assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM medical_safety_fact_revisions "
            +"WHERE session_id = ? AND fact_code = 'F_FLUID_LEAK'",Integer.class,
            checkin.initial().path("sessionId").asText()));
    }

    @Test
    void everyLifecyclePeriodOpensTheRoutesOfItsItemsOverHttp() throws Exception {
        for (var period : LifecyclePeriod.values()) {
            var checkin=startMorningCheckin(period,"safety-"+period.name().toLowerCase());
            var answered=answerAll(checkin,2);
            var expected=expectedRoutes(answered);
            assertEquals(expected,routeIds(answered),period+" "+answered.path("safety"));
            assertEquals(!expected.isEmpty(),answered.path("safety").path("blocking").asBoolean(),period.name());
            var resolved=answerOpenRoutes(checkin,answered,"NO");
            var submitted=postWithKey(checkin.root()+"/submit",json.createObjectNode()
                .put("expectedRevision",resolved.path("revision").asLong()).toString(),checkin.token(),
                "period-submit-"+UUID.randomUUID());
            assertEquals(200,submitted.statusCode(),period+" "+submitted.body());
        }
    }

    @Test
    void checkinSafetyResolutionAfterWindowCloseAutoFinalizesOverHttp() throws Exception {
        var checkin=startMorningCheckin(LifecyclePeriod.POSTPARTUM,"safety-expired");
        var blocked=answerAll(checkin,2);
        assertNotNull(route(blocked,"R12"),blocked.path("safety").toString());
        jdbc.update("UPDATE checkin_sessions SET window_closes_at = ? WHERE session_id = ?",
            java.sql.Timestamp.from(Instant.now().minusSeconds(30)),
            checkin.initial().path("sessionId").asText());
        var held=get(checkin.root(),checkin.token());
        assertEquals(200,held.statusCode(),held.body());
        var heldJson=json.readTree(held.body());
        assertEquals("PARTIAL",heldJson.path("status").asText());
        assertTrue(heldJson.path("safety").path("blocking").asBoolean());
        assertEquals("[\"ANSWER_SAFETY\"]",heldJson.path("allowedActions").toString());

        // R12 asks fainting first; a YES is an emergency. Every other route is skipped (ABSENT, never NO).
        var fainted=answerFact(checkin,heldJson.path("revision").asLong(),"R12","F_FAINTED","YES",
            "deadline-answer-"+UUID.randomUUID());
        assertEquals(200,fainted.statusCode(),fainted.body());
        var data=json.readTree(fainted.body());
        for (var routeId : routeIds(data)) {
            if (!"QUESTION".equals(route(data,routeId).path("state").asText())) continue;
            var skipped=safetyAction(checkin,routeId,"skip",json.createObjectNode()
                .put("expectedRevision",data.path("revision").asLong()),"deadline-skip-"+UUID.randomUUID());
            assertEquals(200,skipped.statusCode(),skipped.body());
            data=json.readTree(skipped.body());
        }
        assertEquals("AUTO_FINALIZED",data.path("status").asText());
        assertEquals("WINDOW_CLOSED",data.path("finalizationReason").asText());
        assertFalse(data.path("safety").path("blocking").asBoolean());
        // Fainting is known to the whole session, so every route that weighs it ends EMERGENCY; the first wins.
        assertEquals("EMERGENCY",route(data,"R12").path("disposition").asText());
        assertTrue(data.path("safety").path("routeCode").asText().startsWith("POSTPARTUM_"),data.path("safety").toString());
        assertEquals("CRITICAL",data.path("safety").path("severity").asText());
        assertEquals("[\"CALL_EMERGENCY\"]",data.path("safety").path("allowedActions").toString());
        var again=get(checkin.root(),checkin.token());
        assertEquals(200,again.statusCode(),again.body());
        assertEquals(data.path("revision").asLong(),json.readTree(again.body()).path("revision").asLong());
    }


    @Test
    void remainingSixPeriodsCheckinCreateAnswerSubmitAndReadOverAuthenticatedHttp() throws Exception {
        for (LifecyclePeriod period : java.util.List.of(
                LifecyclePeriod.CYCLE, LifecyclePeriod.PLANNING,
                LifecyclePeriod.PREGNANCY, LifecyclePeriod.POSTPARTUM,
                LifecyclePeriod.PERIMENOPAUSE, LifecyclePeriod.MENOPAUSE)) {
            String email="ci-"+period.name().substring(0,3).toLowerCase()+"-"+UUID.randomUUID()+"@example.test";
            DELIVERED_CODE.set(null);
            var challenge=post("/api/v1/auth/email/challenges",
                json.createObjectNode().put("email",email).toString(),null);
            assertEquals(202,challenge.statusCode(),period+" "+challenge.body());
            var login=post("/api/v1/auth/email/complete",json.createObjectNode()
                .put("email",email)
                .put("challengeId",json.readTree(challenge.body()).path("challengeId").asText())
                .put("code",DELIVERED_CODE.get()).toString(),null);
            assertEquals(200,login.statusCode(),period+" "+login.body());
            var credentials=json.readTree(login.body());
            String token=credentials.path("accessCredential").asText();
            String userId=authSessions.findById(
                credentials.path("session").path("sessionId").asText()
            ).orElseThrow().getUserId();
            Instant now=Instant.now();
            var profile=new UserProfileEntity(userId,now);
            profile.updateLocalization("en","en-US","US","UTC",now);
            userProfiles.saveAndFlush(profile);
            lifecycleHistory.saveAndFlush(new LifecyclePeriodHistoryEntity(
                UUID.randomUUID().toString(),userId,period,null,
                now.minusSeconds(86400),null,"all-periods-checkin-http",1.0,true));
            var today=get("/api/v1/check-in/today",token);
            assertEquals(200,today.statusCode(),period+" "+today.body());
            assertEquals(period.name(),json.readTree(today.body())
                .path("lifecyclePeriod").asText(),period.name());
            String phase=LocalTime.now(ZoneOffset.UTC).isBefore(LocalTime.NOON)
                ? "MORNING" : "EVENING";
            var start=postWithKey("/api/v1/check-in/sessions",
                json.createObjectNode().put("phase",phase).toString(),token,
                "period-start-"+UUID.randomUUID());
            assertEquals(201,start.statusCode(),period+" "+start.body());
            var initial=json.readTree(start.body());
            assertEquals("DRAFT",initial.path("status").asText(),period.name());
            assertEquals(period.name(),initial.path("lifecyclePeriodAtTime").asText());
            assertTrue(initial.path("items").isArray() && !initial.path("items").isEmpty(),
                period+" "+start.body());
            String endpoint="/api/v1/check-in/sessions/"+initial.path("sessionId").asText();
            String item=initial.path("items").get(0).path("itemCode").asText();
            var patchBody=json.createObjectNode().put("expectedRevision",
                initial.path("revision").asLong());
            patchBody.putArray("answerChanges").addObject()
                .put("itemCode",item).put("value",1);
            var partial=patchWithKey(endpoint,patchBody.toString(),token,
                "period-answer-"+UUID.randomUUID());
            assertEquals(200,partial.statusCode(),period+" "+partial.body());
            var afterPatch=json.readTree(partial.body());
            assertEquals("PARTIAL",afterPatch.path("status").asText(),period.name());
            var submit=postWithKey(endpoint+"/submit",
                json.createObjectNode().put("expectedRevision",
                    afterPatch.path("revision").asLong()).toString(),
                token,"period-submit-"+UUID.randomUUID());
            assertEquals(200,submit.statusCode(),period+" "+submit.body());
            assertEquals("SUBMITTED",json.readTree(submit.body())
                .path("session").path("status").asText(),period.name());
            var stored=get(endpoint,token);
            assertEquals(200,stored.statusCode(),period+" "+stored.body());
            assertEquals("SUBMITTED",json.readTree(stored.body()).path("status").asText());
            var forbidden=patchWithKey(endpoint,patchBody.toString(),token,
                "period-after-submit-"+UUID.randomUUID());
            assertEquals(409,forbidden.statusCode(),period+" "+forbidden.body());
        }
    }
}
