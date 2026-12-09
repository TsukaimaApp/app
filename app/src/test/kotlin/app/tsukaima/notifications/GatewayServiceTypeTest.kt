package app.tsukaima.notifications

import android.content.pm.ServiceInfo
import org.junit.Assert.assertEquals
import org.junit.Test

/** Which foreground service type the background connection runs as: `dataSync` is time-limited from Android 15. */
class GatewayServiceTypeTest {
    @Test
    fun specialUseWhereItExistsAndDataSyncBefore() {
        for (sdk in 29..33) assertEquals("API $sdk", ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC, GatewayService.foregroundType(sdk))
        for (sdk in 34..37) assertEquals("API $sdk", ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, GatewayService.foregroundType(sdk))
    }
}
