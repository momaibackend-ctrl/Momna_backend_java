package com.momna.modules.myday;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.momna.modules.myday.application.MyDayCardSetParser;
import com.momna.modules.myday.application.MyDayException;
import java.util.List;
import net.jqwik.api.*;
import net.jqwik.api.constraints.IntRange;
import org.junit.jupiter.api.Test;

/** The output contract of the My Day prompts v1.3: 3+3+3 cards, exactly 7 fields each, and the TodayBrief. */
class MyDayCardSetParserTest {
    private static final List<String> FIELDS = List.of(
        "title", "microcopy", "what_to_do", "why_today", "how_to_do", "if_skipped", "support");
    private final ObjectMapper mapper = new ObjectMapper();
    private final MyDayCardSetParser parser = new MyDayCardSetParser(mapper);

    @Test
    void validSpecOutputBecomesNineOrderedCards() {
        var cards = parser.parse(valid().toString());
        assertEquals(9, cards.size());
        assertEquals(List.of("AM", "AM", "AM", "PM", "PM", "PM", "OPTIONAL", "OPTIONAL", "OPTIONAL"),
            cards.stream().map(c -> c.slot()).toList());
        assertEquals(List.of(1, 2, 3, 1, 2, 3, 1, 2, 3), cards.stream().map(c -> c.position()).toList());
        assertEquals("evening 2 title", cards.get(4).title());
        assertEquals("evening 2 support", cards.get(4).support());
    }

    @Test
    void malformedOutputsAreRejected() {
        assertInvalid("not json");
        assertInvalid("[]");
        var missingGroup = valid(); missingGroup.remove("optional"); assertInvalid(missingGroup.toString());
        var extraGroup = valid(); extraGroup.putArray("night"); assertInvalid(extraGroup.toString());
        var twoCards = valid(); twoCards.withArray("morning").remove(2); assertInvalid(twoCards.toString());
        var missingField = valid(); ((ObjectNode) missingField.withArray("evening").get(0)).remove("support");
        assertInvalid(missingField.toString());
        var extraField = valid(); ((ObjectNode) extraField.withArray("evening").get(0)).put("diagnosis", "x");
        assertInvalid(extraField.toString());
        var blank = valid(); ((ObjectNode) blank.withArray("optional").get(1)).put("why_today", "  ");
        assertInvalid(blank.toString());
        var number = valid(); ((ObjectNode) number.withArray("optional").get(1)).put("title", 7);
        assertInvalid(number.toString());
        var longTitle = valid(); ((ObjectNode) longTitle.withArray("morning").get(0))
            .put("title", "one two three four five six seven eight");
        assertInvalid(longTitle.toString());
    }

    @Property(tries = 300)
    void removingOrBlankingAnyFieldOfAnyCardIsRejected(
        @ForAll @IntRange(min = 0, max = 2) int group,
        @ForAll @IntRange(min = 0, max = 2) int card,
        @ForAll @IntRange(min = 0, max = 6) int field,
        @ForAll boolean remove
    ) {
        var root = valid();
        var target = (ObjectNode) root.withArray(List.of("morning", "evening", "optional").get(group)).get(card);
        if (remove) target.remove(FIELDS.get(field)); else target.put(FIELDS.get(field), "");
        assertInvalid(root.toString());
    }

    @Property(tries = 200)
    void anyWellFormedSetParsesToItsOwnContent(@ForAll("words") String word) {
        var root = valid();
        ((ObjectNode) root.withArray("optional").get(2)).put("microcopy", word);
        var cards = parser.parse(root.toString());
        assertEquals(word.trim(), cards.get(8).microcopy());
        assertEquals(9, cards.size());
    }

    @Provide
    Arbitrary<String> words() {
        return Arbitraries.strings().withCharRange('a', 'z').ofMinLength(1).ofMaxLength(40);
    }

    private void assertInvalid(String text) {
        assertEquals("MY_DAY_OUTPUT_INVALID", assertThrows(MyDayException.class, () -> parser.parse(text)).code());
    }

    // ---- TodayBrief (prompts v1.3, Product decision 02.12.2026) ----

    @Test
    void theBriefIsParsedWithServerOrderedSections() {
        var root = valid();
        var sections = (com.fasterxml.jackson.databind.node.ArrayNode) root.get("today_brief").get("details").get("sections");
        sections.insert(0, mapper.createObjectNode().put("code", "checkin").put("text", "What you shared lowered the bar."));
        var plan = parser.parsePlan(root.toString(), true);
        assertEquals("Not the day for big decisions", plan.brief().title());
        assertEquals(List.of("why_these_steps", "checkin"), plan.brief().sections().stream().map(x -> x.code()).toList());
        assertEquals(1, plan.brief().paragraphs().size());
        assertEquals(9, plan.cards().size());
    }

    @Test
    void theBriefRulesAreEnforced() {
        var none = valid(); none.remove("today_brief"); assertInvalid(none.toString());
        var longTitle = valid(); brief(longTitle).put("title", "one two three four five six seven eight nine");
        assertInvalid(longTitle.toString());
        var eight = valid(); brief(eight).put("title", "one two three four five six seven eight");
        parser.parse(eight.toString());
        var threeSentences = valid(); brief(threeSentences).put("summary", "One. Two! Three?");
        assertInvalid(threeSentences.toString());
        var noWhy = valid(); ((ObjectNode) brief(noWhy).get("details")).putArray("sections");
        assertInvalid(noWhy.toString());
        var unknown = valid(); sections(unknown).addObject().put("code", "doctor").put("text", "x");
        assertInvalid(unknown.toString());
        var twice = valid(); sections(twice).addObject().put("code", "why_these_steps").put("text", "again");
        assertInvalid(twice.toString());
        var noParagraph = valid(); ((ObjectNode) brief(noParagraph).get("details")).putArray("paragraphs");
        assertInvalid(noParagraph.toString());
        var threeParagraphs = valid();
        ((ObjectNode) brief(threeParagraphs).get("details")).putArray("paragraphs").add("a").add("b").add("c");
        assertInvalid(threeParagraphs.toString());
        var extra = valid(); brief(extra).put("doctor_line", "x"); assertInvalid(extra.toString());
    }

    @Test
    void theCheckinSectionNeedsACheckin() {
        var root = valid();
        sections(root).addObject().put("code", "checkin").put("text", "Your evening answers shaped this.");
        var text = root.toString();
        assertEquals("MY_DAY_OUTPUT_INVALID",
            assertThrows(MyDayException.class, () -> parser.parsePlan(text, false)).code());
        assertEquals(2, parser.parsePlan(text, true).brief().sections().size());
        assertEquals(2, parser.parsePlan(text, null).brief().sections().size(), "unknown: allowed, never required");
        assertEquals(1, parser.parsePlan(valid().toString(), true).brief().sections().size(), "never required");
    }

    @Test
    void sentencesAreCountedByTheirEndMarks() {
        assertEquals(1, MyDayCardSetParser.sentences("No end mark at all"));
        assertEquals(1, MyDayCardSetParser.sentences("Energy may dip after lunch."));
        assertEquals(2, MyDayCardSetParser.sentences("Energy may dip after lunch. Plan the hard thing early."));
        assertEquals(2, MyDayCardSetParser.sentences("Wait… then go. "));
        assertEquals(2, MyDayCardSetParser.sentences("Сегодня сил меньше. Начни с простого!"));
        assertEquals(3, MyDayCardSetParser.sentences("One. Two. Three"));
        assertEquals(1, MyDayCardSetParser.sentences("Version 1.3 works"), "a dot inside a word is no end");
    }

    /** Every brief title of at most 8 words passes; 9 and more never do. */
    @Property(tries = 200)
    void theBriefTitleLimitIsEightWords(@ForAll @IntRange(min = 1, max = 14) int count) {
        var root = valid();
        brief(root).put("title", String.join(" ", java.util.Collections.nCopies(count, "word")));
        if (count <= MyDayCardSetParser.MAX_BRIEF_TITLE_WORDS) parser.parse(root.toString());
        else assertInvalid(root.toString());
    }

    private static ObjectNode brief(ObjectNode root) {
        return (ObjectNode) root.get("today_brief");
    }

    private static com.fasterxml.jackson.databind.node.ArrayNode sections(ObjectNode root) {
        return (com.fasterxml.jackson.databind.node.ArrayNode) root.get("today_brief").get("details").get("sections");
    }

    private ObjectNode valid() {
        var root = mapper.createObjectNode();
        for (var group : List.of("morning", "evening", "optional")) {
            var array = root.putArray(group);
            for (int i = 1; i <= 3; i++) {
                var card = array.addObject();
                for (var field : FIELDS) card.put(field, group + " " + i + " " + field);
            }
        }
        var brief = root.putObject("today_brief");
        brief.put("title", "Not the day for big decisions");
        brief.put("summary", "Energy is likely lower after lunch. One early win carries the day.");
        var details = brief.putObject("details");
        details.putArray("paragraphs").add("The hard call fits the morning better than the evening.");
        details.putArray("sections").addObject().put("code", "why_these_steps")
            .put("text", "The morning cards take the effort while it's there.");
        return root;
    }
}
