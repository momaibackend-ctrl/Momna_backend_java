package com.momna.modules.profile.application;

import static org.junit.jupiter.api.Assertions.*;

import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import org.junit.jupiter.api.Test;

/**
 * The one age rule (MOMNA-1361, Product decision 01.12.2026): from the birth year alone, 18 is certain when
 * {@code year + 19 <= currentYear}. Invariants over years and dates, plus the boundary examples.
 */
class BirthYearPolicyPropertyTest {

    /** The rule is exactly the strict variant the owner chose. */
    @Property(tries = 500, seed = "20261201")
    void certainlyAdultIsBirthYearPlusNineteenAtMostTheCurrentYear(
        @ForAll @IntRange(min = 1900, max = 2100) int birthYear,
        @ForAll @IntRange(min = 1900, max = 2100) int currentYear
    ) {
        boolean expected = birthYear <= currentYear && birthYear + 19 <= currentYear;
        assertEquals(expected, BirthYearPolicy.certainlyAdult(birthYear, currentYear));
    }

    /** Never too early: whoever the rule calls adult is 18 on every day of the current year. */
    @Property(tries = 500, seed = "20261202")
    void theCertainAgeIsNeverMoreThanTheRealAgeOnAnyDayOfTheYear(
        @ForAll @IntRange(min = 1900, max = 2100) int birthYear,
        @ForAll @IntRange(min = 0, max = 120) int yearsLater,
        @ForAll @IntRange(min = 1, max = 365) int birthDay,
        @ForAll @IntRange(min = 1, max = 365) int today
    ) {
        int currentYear = birthYear + yearsLater;
        Integer certain = BirthYearPolicy.certainAge(birthYear, currentYear);
        assertNotNull(certain);
        int realAge = today >= birthDay ? yearsLater : yearsLater - 1;
        assertTrue(certain <= Math.max(0, realAge), certain + " > " + realAge);
        assertTrue(realAge - certain <= 1, "at most one year too careful");
    }

    /** Once adult, adult in every later year; the age grows by one a year. */
    @Property(tries = 300, seed = "20261203")
    void adulthoodIsMonotonicInTheCurrentYear(
        @ForAll @IntRange(min = 1900, max = 2080) int birthYear,
        @ForAll @IntRange(min = 1900, max = 2099) int currentYear
    ) {
        if (BirthYearPolicy.certainlyAdult(birthYear, currentYear)) {
            assertTrue(BirthYearPolicy.certainlyAdult(birthYear, currentYear + 1));
        }
        var now = BirthYearPolicy.certainAge(birthYear, currentYear);
        var next = BirthYearPolicy.certainAge(birthYear, currentYear + 1);
        if (now != null && now > 0) assertEquals(now + 1, next);
    }

    /** No valid year, no age and nothing 18+. */
    @Property(tries = 200, seed = "20261204")
    void anImpossibleYearGivesNoAge(
        @ForAll @IntRange(min = -5000, max = 1899) int tooEarly,
        @ForAll @IntRange(min = 1, max = 500) int yearsAhead
    ) {
        int currentYear = 2026;
        assertNull(BirthYearPolicy.certainAge(tooEarly, currentYear));
        assertNull(BirthYearPolicy.certainAge(currentYear + yearsAhead, currentYear));
        assertFalse(BirthYearPolicy.certainlyAdult(tooEarly, currentYear));
        assertFalse(BirthYearPolicy.certainlyAdult(currentYear + yearsAhead, currentYear));
    }

    @Test
    void theBoundaryIn2026() {
        assertTrue(BirthYearPolicy.certainlyAdult(2007, 2026), "2007 + 19 = 2026");
        assertFalse(BirthYearPolicy.certainlyAdult(2008, 2026), "born 2008: 17 or 18 in 2026, not certain");
        assertFalse(BirthYearPolicy.certainlyAdult(null, 2026), "no year, nothing 18+");
        assertEquals(17, BirthYearPolicy.certainAge(2008, 2026));
        assertEquals(0, BirthYearPolicy.certainAge(2026, 2026));
        assertEquals(125, BirthYearPolicy.certainAge(1900, 2026));
    }
}
