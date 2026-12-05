package rs.novica.dobarboiler.domain

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TempWatchRulesTest {

    @Test fun `still heating below target is not reached`() =
        assertFalse(TempWatchRules.reached(waterTemp = 62.0, heatReq = true, reqTemp = 70.0, target = 70))

    @Test fun `within half a degree counts as reached`() =
        assertTrue(TempWatchRules.reached(waterTemp = 69.5, heatReq = true, reqTemp = 70.0, target = 70))

    @Test fun `thermostat idle just under the target counts as reached`() =
        assertTrue(TempWatchRules.reached(waterTemp = 68.2, heatReq = false, reqTemp = 70.0, target = 70))

    @Test fun `idle but far below the target is not reached`() =
        assertFalse(TempWatchRules.reached(waterTemp = 60.0, heatReq = false, reqTemp = 70.0, target = 70))

    @Test fun `idle at a lower setpoint is not reached`() =
        assertFalse(TempWatchRules.reached(waterTemp = 59.0, heatReq = false, reqTemp = 60.0, target = 70))
}
