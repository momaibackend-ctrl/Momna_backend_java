package com.momna.modules.myday.application;

import com.momna.modules.myday.application.MyDayViews.BriefSectionView;
import com.momna.modules.myday.application.MyDayViews.TodayBriefView;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The server-owned labels of the TodayBrief block (prompts v1.3, Product decision 02.12.2026) and its stored
 * form. Section headers follow the code: why_these_steps → «WHY THESE STEPS TODAY» / «ПОЧЕМУ ТАКОЙ ПЛАН»,
 * checkin → «CHECK-IN» / «ЧЕК-ИН». RU approved by Product 02.12.2026.
 */
public final class MyDayBriefTexts {
    public static final String VERSION = "myday.brief-texts.v1";

    private static final Map<String, String> HEADER = Map.of(
        "en", "WHAT MOMNA SEES TODAY",
        "ru", "ЧТО MOMNA ВИДИТ СЕГОДНЯ");
    private static final Map<String, Map<String, String>> SECTION_HEADERS = Map.of(
        "en", Map.of(MyDayCardSetParser.WHY_THESE_STEPS, "WHY THESE STEPS TODAY", MyDayCardSetParser.CHECKIN, "CHECK-IN"),
        "ru", Map.of(MyDayCardSetParser.WHY_THESE_STEPS, "ПОЧЕМУ ТАКОЙ ПЛАН", MyDayCardSetParser.CHECKIN, "ЧЕК-ИН"));

    private MyDayBriefTexts() {}

    public static String header(String language) {
        return HEADER.get(lang(language));
    }

    public static String sectionHeader(String code, String language) {
        return SECTION_HEADERS.get(lang(language)).get(code);
    }

    /** The stored form of a brief; null stays null. */
    public static Map<String, Object> store(MyDayCards.TodayBrief brief) {
        if (brief == null) return null;
        var sections = new ArrayList<Map<String, Object>>();
        for (var section : brief.sections()) sections.add(Map.of("code", section.code(), "text", section.text()));
        var out = new LinkedHashMap<String, Object>();
        out.put("title", brief.title());
        out.put("summary", brief.summary());
        out.put("paragraphs", List.copyOf(brief.paragraphs()));
        out.put("sections", List.copyOf(sections));
        return out;
    }

    /** The view of a stored brief in the day's language; null when the day has none. */
    public static TodayBriefView view(Map<String, Object> stored, String language) {
        if (stored == null) return null;
        var paragraphs = new ArrayList<String>();
        if (stored.get("paragraphs") instanceof List<?> list) for (var p : list) paragraphs.add(String.valueOf(p));
        var sections = new ArrayList<BriefSectionView>();
        if (stored.get("sections") instanceof List<?> list) {
            for (var item : list) {
                if (item instanceof Map<?, ?> map && map.get("code") instanceof String code) {
                    var header = sectionHeader(code, language);
                    if (header != null) sections.add(new BriefSectionView(code, header, String.valueOf(map.get("text"))));
                }
            }
        }
        return new TodayBriefView(header(language), str(stored.get("title")), str(stored.get("summary")),
            List.copyOf(paragraphs), List.copyOf(sections));
    }

    private static String str(Object value) {
        return value == null ? null : value.toString();
    }

    private static String lang(String language) {
        return language != null && language.toLowerCase(java.util.Locale.ROOT).startsWith("ru") ? "ru" : "en";
    }
}
