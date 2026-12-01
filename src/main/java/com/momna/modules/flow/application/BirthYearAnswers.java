package com.momna.modules.flow.application;

import com.momna.modules.profile.application.BirthYearPolicy;
import java.util.Map;

/**
 * The birth year in router answers (MOMNA-1361). Router v3 asks only the year ({@code profile.birth_year});
 * a router v2 session still holds the full date ({@code profile.birth_date}), whose year counts the same way.
 */
public final class BirthYearAnswers {
    public static final String BIRTH_YEAR = "profile.birth_year";
    public static final String BIRTH_DATE = "profile.birth_date";
    /** The flow condition value of the certain age, as {@code numberGte("context:age", "18")} reads it. */
    public static final String AGE_CONTEXT = "context:age";

    private BirthYearAnswers() {}

    /** The year under {@code prefix + field}, the year first; {@code null} when neither was answered. */
    public static Integer year(Map<String, Map<String, Object>> answers, String prefix) {
        if (answers == null) return null;
        var year = number(answers.get(prefix + BIRTH_YEAR));
        if (year != null) return year;
        var date = text(answers.get(prefix + BIRTH_DATE));
        if (date != null && date.length() >= 4) {
            try {
                return Integer.parseInt(date.substring(0, 4));
            } catch (NumberFormatException notADate) {
                return null;
            }
        }
        return null;
    }

    /**
     * The certain age as a flow payload for {@link #AGE_CONTEXT}, from the router's year carried into this
     * onboarding; {@code null} without a valid year, so every 18+ step stays closed.
     */
    public static Map<String, Object> ageContext(Map<String, Map<String, Object>> values, int currentYear) {
        var age = BirthYearPolicy.certainAge(year(values, "transition:"), currentYear);
        return age == null ? null : Map.of("kind", "NUMBER", "value", age);
    }

    private static Integer number(Map<String, Object> payload) {
        var value = inner(payload);
        if (value instanceof Number n) {
            return n.doubleValue() == Math.rint(n.doubleValue()) ? n.intValue() : null;
        }
        if (value instanceof String s) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException notANumber) {
                return null;
            }
        }
        return null;
    }

    private static String text(Map<String, Object> payload) {
        var value = inner(payload);
        return value instanceof String s ? s : null;
    }

    private static Object inner(Map<String, Object> payload) {
        if (payload == null) return null;
        var value = payload.get("value");
        if (value instanceof Map<?, ?> nested) value = nested.get("value");
        return value;
    }
}
