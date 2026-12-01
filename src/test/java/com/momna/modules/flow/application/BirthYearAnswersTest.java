package com.momna.modules.flow.application;

import static org.junit.jupiter.api.Assertions.*;

import com.momna.modules.flow.bootstrap.StandardFlowDefinitionCatalog;
import com.momna.modules.flow.infrastructure.FlowDefinitionEntity;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * MOMNA-1361: the router asks only the birth year (router v3); the onboarding's 18+ questions open only when
 * the year makes 18 certain ({@code year + 19 <= current year}), and never without a year.
 */
class BirthYearAnswersTest {
    private static final int YEAR = 2026;

    private static Map<String, Object> number(Object value) {
        return Map.of("kind", "NUMBER", "value", value);
    }

    @Test
    void theRouterAsksTheYearOnlyAndTheYearMayBeDeclined() {
        var router = StandardFlowDefinitionCatalog.all().stream()
            .filter(x -> x.key().equals("lifecycle-router")).findFirst().orElseThrow();
        assertEquals(3, router.version());
        var steps = (List<?>) router.definitionJson().get("steps");
        var birth = steps.stream().map(x -> (Map<?, ?>) x)
            .filter(x -> "birth_year".equals(x.get("stepId"))).findFirst().orElseThrow();
        assertEquals("profile.birth_year", birth.get("fieldId"));
        assertEquals(Boolean.TRUE, birth.get("skippable"), "«Prefer not to answer» is the skip");
        assertTrue(steps.stream().map(x -> ((Map<?, ?>) x).get("fieldId")).noneMatch("profile.birth_date"::equals));
        assertEquals(2, steps.indexOf(birth), "third, after the name and the country");
    }

    @Test
    void theYearComesFromTheYearOrFromAnOlderFullDate() {
        assertEquals(1990, BirthYearAnswers.year(Map.of("profile.birth_year", number(1990)), ""));
        assertEquals(1990, BirthYearAnswers.year(Map.of("profile.birth_year", number("1990")), ""));
        assertEquals(2011, BirthYearAnswers.year(Map.of("profile.birth_date",
            Map.of("kind", "DATE", "value", "2011-05-04")), ""), "a router v2 session");
        assertEquals(1990, BirthYearAnswers.year(Map.of("transition:profile.birth_year", number(1990)), "transition:"));
        assertNull(BirthYearAnswers.year(Map.of(), ""), "declined");
        assertNull(BirthYearAnswers.year(Map.of("profile.birth_year", number(1990.5)), ""));
    }

    @Test
    void theEighteenPlusQuestionsOpenOnlyWhenTheYearMakesEighteenCertain() {
        var spec = StandardFlowDefinitionCatalog.all().stream()
            .filter(x -> x.key().equals("period-onboarding-menarche")).findFirst().orElseThrow();
        var model = FlowDefinitionModel.from(new FlowDefinitionEntity(spec.key(), spec.version(), spec.type(), null,
            spec.period(), null, spec.definitionJson(), 1, Instant.parse("2026-12-01T00:00:00Z")));
        var sexActive = model.conditions().get("onboarding.menarche.sex_active");
        assertNotNull(sexActive, "the 18+ question is conditional");

        assertFalse(asked(sexActive, null), "no year: closed");
        assertFalse(asked(sexActive, 2013), "13");
        assertFalse(asked(sexActive, 2008), "17 or 18: not certain");
        assertTrue(asked(sexActive, 2007), "2007 + 19 = 2026");
        assertTrue(asked(sexActive, 1990));
    }

    private static boolean asked(FlowDefinitionModel.Condition condition, Integer birthYear) {
        var values = new HashMap<String, Map<String, Object>>();
        if (birthYear != null) values.put("transition:profile.birth_year", number(birthYear));
        var age = BirthYearAnswers.ageContext(values, YEAR);
        if (age != null) values.put(BirthYearAnswers.AGE_CONTEXT, age);
        return FlowConditionEvaluator.matches(condition, values);
    }
}
