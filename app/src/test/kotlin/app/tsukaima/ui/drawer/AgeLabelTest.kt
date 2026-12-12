package app.tsukaima.ui.drawer

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The longer ranges of [ageLabel], which DrawerViewModelTest.ageLabelFormats leaves out: weeks (7 to 29 days),
 * months (30 to 364 days), years, and a start in the future (clock skew). Each range is pinned at both edges so an
 * off-by-one in the `when` bounds shows up. These labels are on every drawer row older than a week.
 */
class AgeLabelTest {
    private val now = 1_800_000_000_000L
    private val nowSec = now / 1000.0

    @Test
    fun sevenDaysReadsOneWeek() {
        assertEquals("1w", ageLabel(nowSec - 7 * 86_400, now))
    }

    @Test
    fun twentyNineDaysIsStillWeeks() {
        assertEquals("4w", ageLabel(nowSec - 29 * 86_400, now))
    }

    @Test
    fun thirtyDaysReadsOneMonth() {
        assertEquals("1mo", ageLabel(nowSec - 30 * 86_400, now))
    }

    @Test
    fun threeHundredSixtyFourDaysIsStillMonths() {
        assertEquals("12mo", ageLabel(nowSec - 364 * 86_400, now))
    }

    @Test
    fun threeHundredSixtyFiveDaysReadsOneYear() {
        assertEquals("1y", ageLabel(nowSec - 365 * 86_400, now))
    }

    @Test
    fun aStartInTheFutureReadsNow() {
        assertEquals("now", ageLabel(nowSec + 3_600, now))
    }
}
