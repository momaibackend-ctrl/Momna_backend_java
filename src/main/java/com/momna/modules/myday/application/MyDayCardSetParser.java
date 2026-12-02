package com.momna.modules.myday.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Parses the generation spec's JSON output, prompts v1.3 ({@code MY_DAY_PLAN_V2}):
 * {"morning":[3],"evening":[3],"optional":[3],"today_brief":{...}}, each card with exactly title, microcopy,
 * what_to_do, why_today, how_to_do, if_skipped, support, and the brief with title, summary and
 * details {paragraphs[], sections[{code,text}]}. Anything else is MY_DAY_OUTPUT_INVALID: the spec says an
 * invalid answer is never cached or shown.
 *
 * <p>The brief (Product decision 02.12.2026): title at most 8 words, summary at most 2 sentences,
 * 1–2 paragraphs, {@code why_these_steps} always, {@code checkin} only when the day used a Check-in.
 */
public final class MyDayCardSetParser {
    private static final Map<String, String> GROUPS = Map.of("morning", "AM", "evening", "PM", "optional", "OPTIONAL");
    private static final Set<String> ROOT = Set.of("morning", "evening", "optional", "today_brief");
    private static final Set<String> FIELDS = Set.of(
        "title", "microcopy", "what_to_do", "why_today", "how_to_do", "if_skipped", "support");
    private static final Set<String> BRIEF = Set.of("title", "summary", "details");
    private static final Set<String> BRIEF_DETAILS = Set.of("paragraphs", "sections");
    private static final Set<String> SECTION = Set.of("code", "text");
    public static final String WHY_THESE_STEPS = "why_these_steps";
    public static final String CHECKIN = "checkin";
    private static final List<String> SECTION_ORDER = List.of(WHY_THESE_STEPS, CHECKIN);
    private static final int MAX_TITLE_WORDS = 7;
    public static final int MAX_BRIEF_TITLE_WORDS = 8;
    public static final int MAX_SUMMARY_SENTENCES = 2;
    public static final int MAX_PARAGRAPHS = 2;
    /** A sentence ends with . ! ? or … (possibly repeated or closed by a quote/bracket) before a space or the end. */
    private static final Pattern SENTENCE_END = Pattern.compile("[.!?…]+[\"'»”)\\]]*(?=\\s|$)");

    private final ObjectMapper mapper;

    public MyDayCardSetParser(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    /** The cards of a v1.3 answer whose Check-in use is not known (the brief may hold a checkin section). */
    public List<MyDayCards.Card> parse(String text) {
        return parsePlan(text, null).cards();
    }

    /**
     * The whole plan. {@code checkinUsed} false forbids the {@code checkin} section; null (unknown) allows it;
     * the section is never required.
     */
    public MyDayCards.Plan parsePlan(String text, Boolean checkinUsed) {
        JsonNode root;
        try {
            root = mapper.readTree(text);
        } catch (Exception failure) {
            throw invalid("My Day output is not JSON");
        }
        if (root == null || !root.isObject() || !names(root).equals(ROOT)) {
            throw invalid("My Day output must contain exactly morning, evening, optional and today_brief");
        }
        var cards = new ArrayList<MyDayCards.Card>();
        for (var group : List.of("morning", "evening", "optional")) {
            var items = root.get(group);
            if (!items.isArray() || items.size() != MyDayCards.CARDS_PER_SLOT) {
                throw invalid("Every My Day group must have exactly 3 cards");
            }
            for (int index = 0; index < items.size(); index++) {
                var card = items.get(index);
                if (!card.isObject() || !names(card).equals(FIELDS)) {
                    throw invalid("Every My Day card must have exactly the 7 spec fields");
                }
                for (var field : FIELDS) {
                    if (!card.get(field).isTextual() || card.get(field).asText().isBlank()) {
                        throw invalid("My Day card fields must be non-empty text");
                    }
                }
                var title = card.get("title").asText().trim();
                if (words(title) > MAX_TITLE_WORDS) {
                    throw invalid("My Day card title exceeds 7 words");
                }
                cards.add(new MyDayCards.Card(GROUPS.get(group), index + 1, title,
                    text(card, "microcopy"), text(card, "what_to_do"), text(card, "why_today"),
                    text(card, "how_to_do"), text(card, "if_skipped"), text(card, "support")));
            }
        }
        MyDayCards.requireComplete(cards);
        return new MyDayCards.Plan(cards, brief(root.get("today_brief"), checkinUsed));
    }

    private MyDayCards.TodayBrief brief(JsonNode brief, Boolean checkinUsed) {
        if (brief == null || !brief.isObject() || !names(brief).equals(BRIEF)) {
            throw invalid("today_brief must have exactly title, summary and details");
        }
        var title = nonBlank(brief.get("title"), "today_brief.title");
        if (words(title) > MAX_BRIEF_TITLE_WORDS) throw invalid("today_brief.title exceeds 8 words");
        var summary = nonBlank(brief.get("summary"), "today_brief.summary");
        if (sentences(summary) > MAX_SUMMARY_SENTENCES) throw invalid("today_brief.summary exceeds 2 sentences");

        var details = brief.get("details");
        if (details == null || !details.isObject() || !names(details).equals(BRIEF_DETAILS)) {
            throw invalid("today_brief.details must have exactly paragraphs and sections");
        }
        var paragraphNodes = details.get("paragraphs");
        if (!paragraphNodes.isArray() || paragraphNodes.isEmpty() || paragraphNodes.size() > MAX_PARAGRAPHS) {
            throw invalid("today_brief.details.paragraphs must have 1 or 2 paragraphs");
        }
        var paragraphs = new ArrayList<String>();
        for (var paragraph : paragraphNodes) paragraphs.add(nonBlank(paragraph, "today_brief paragraph"));

        var sectionNodes = details.get("sections");
        if (!sectionNodes.isArray()) throw invalid("today_brief.details.sections must be a list");
        var byCode = new java.util.HashMap<String, String>();
        for (var section : sectionNodes) {
            if (!section.isObject() || !names(section).equals(SECTION)) {
                throw invalid("Every today_brief section must have exactly code and text");
            }
            var code = section.get("code").isTextual() ? section.get("code").asText() : null;
            if (!SECTION_ORDER.contains(code)) throw invalid("Unknown today_brief section code");
            if (byCode.put(code, nonBlank(section.get("text"), "today_brief section text")) != null) {
                throw invalid("today_brief section codes must be unique");
            }
        }
        if (!byCode.containsKey(WHY_THESE_STEPS)) throw invalid("today_brief needs the why_these_steps section");
        if (byCode.containsKey(CHECKIN) && Boolean.FALSE.equals(checkinUsed)) {
            throw invalid("today_brief has a checkin section on a day without a Check-in");
        }
        var sections = new ArrayList<MyDayCards.BriefSection>();
        for (var code : SECTION_ORDER) {
            if (byCode.containsKey(code)) sections.add(new MyDayCards.BriefSection(code, byCode.get(code)));
        }
        return new MyDayCards.TodayBrief(title, summary, paragraphs, sections);
    }

    /** Words separated by whitespace. */
    public static int words(String text) {
        var trimmed = text.trim();
        return trimmed.isEmpty() ? 0 : trimmed.split("\\s+").length;
    }

    /** Sentences: each end mark (. ! ? …) followed by a space or the end; a text without one is one sentence. */
    public static int sentences(String text) {
        var trimmed = text.trim();
        if (trimmed.isEmpty()) return 0;
        var matcher = SENTENCE_END.matcher(trimmed);
        int count = 0;
        int lastEnd = 0;
        while (matcher.find()) {
            count++;
            lastEnd = matcher.end();
        }
        if (lastEnd < trimmed.length() && !trimmed.substring(lastEnd).isBlank()) count++;
        return count;
    }

    private static String nonBlank(JsonNode node, String field) {
        if (node == null || !node.isTextual() || node.asText().isBlank()) {
            throw invalid(field + " must be non-empty text");
        }
        return node.asText().trim();
    }

    private static String text(JsonNode card, String field) {
        return card.get(field).asText().trim();
    }

    private static Set<String> names(JsonNode node) {
        var names = new HashSet<String>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static MyDayException invalid(String message) {
        return new MyDayException("MY_DAY_OUTPUT_INVALID", message);
    }
}
