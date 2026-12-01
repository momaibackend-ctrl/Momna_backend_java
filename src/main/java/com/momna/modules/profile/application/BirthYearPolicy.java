package com.momna.modules.profile.application;

import java.time.Clock;
import java.time.LocalDate;

/**
 * The one age rule (Product decision 01.12.2026, MOMNA-1361). Only the birth year is collected, so the server
 * counts the age the person has certainly reached: someone born in {@code year} is at least
 * {@code currentYear - year - 1} years old on every day of {@code currentYear}. 18+ content (the calendar
 * "After sex" toggle, the onboarding questions on sexual life) needs that certain age, so
 * {@code year + 19 <= currentYear}. Without a year nothing 18+ is shown.
 */
public final class BirthYearPolicy {
    public static final int EARLIEST = 1900;
    public static final int ADULT_AGE = 18;

    private BirthYearPolicy() {}

    /** The current year by the server's UTC date; the user's local year differs at most on New Year's Eve. */
    public static int currentYear(Clock clock) {
        return LocalDate.now(clock).getYear();
    }

    /** Whether a birth year is one a person can give: from {@value #EARLIEST} to the current year. */
    public static boolean valid(Integer birthYear, int currentYear) {
        return birthYear != null && birthYear >= EARLIEST && birthYear <= currentYear;
    }

    /** The age certainly reached on every day of {@code currentYear}, or {@code null} without a valid year. */
    public static Integer certainAge(Integer birthYear, int currentYear) {
        if (!valid(birthYear, currentYear)) return null;
        return Math.max(0, currentYear - birthYear - 1);
    }

    /** {@code year + 19 <= currentYear}: 18 is certain. No year, no 18+. */
    public static boolean certainlyAdult(Integer birthYear, int currentYear) {
        var age = certainAge(birthYear, currentYear);
        return age != null && age >= ADULT_AGE;
    }
}
