package com.hz35remote.app

import com.hz35remote.app.data.ComfortCloudClient
import com.hz35remote.app.data.ComfortCloudDevice
import com.hz35remote.app.data.ComfortCloudSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentMatchers.anyMap
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume
import org.mockito.Mockito.`when`

@OptIn(ExperimentalCoroutinesApi::class)
class HeatPumpViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val client = mock(ComfortCloudClient::class.java)
    private val requests = mutableListOf<Double>()
    private var onRequest: (Double) -> Unit = {}
    private val commands = mutableListOf<Map<String, Number>>()
    private var onControl: (Map<String, Number>) -> ComfortCloudSnapshot? = { null }

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `four rapid taps select 24 before the device responds`() = runTest(dispatcher) {
        val model = viewModel()

        repeat(4) { model.send(HeatPumpAction.IncreaseTemperature) }

        assertEquals(24.0, model.uiState.pendingTargetTemperature)
        assertEquals(20.0, model.uiState.targetTemperature, 0.0)
        assertTrue(model.uiState.isBusy)
        advanceUntilIdle()
        assertEquals(listOf(24.0), requests)
        assertEquals(24.0, model.uiState.targetTemperature, 0.0)
        assertNull(model.uiState.pendingTargetTemperature)
        assertFalse(model.uiState.isBusy)
    }

    @Test
    fun `taps during a request send only the latest queued target`() = runTest(dispatcher) {
        val model = viewModel()
        onRequest = { target ->
            if (target == 21.0) {
                repeat(3) { model.send(HeatPumpAction.IncreaseTemperature) }
                assertEquals(24.0, model.uiState.pendingTargetTemperature)
            } else {
                assertEquals(24.0, model.uiState.pendingTargetTemperature)
                assertEquals(21.0, model.uiState.targetTemperature, 0.0)
            }
        }

        model.send(HeatPumpAction.IncreaseTemperature)
        advanceUntilIdle()

        assertEquals(listOf(21.0, 24.0), requests)
        assertEquals(24.0, model.uiState.targetTemperature, 0.0)
        assertNull(model.uiState.pendingAction)
    }

    @Test
    fun `direction can reverse while the first command is pending`() = runTest(dispatcher) {
        val model = viewModel()
        onRequest = { target ->
            if (target == 21.0) {
                model.send(HeatPumpAction.DecreaseTemperature)
                model.send(HeatPumpAction.DecreaseTemperature)
                assertEquals(19.0, model.uiState.pendingTargetTemperature)
            }
        }

        model.send(HeatPumpAction.IncreaseTemperature)
        advanceUntilIdle()

        assertEquals(listOf(21.0, 19.0), requests)
        assertEquals(19.0, model.uiState.targetTemperature, 0.0)
    }

    @Test
    fun `queued target equal to the active command does not send again`() = runTest(dispatcher) {
        val model = viewModel()
        onRequest = {
            model.send(HeatPumpAction.IncreaseTemperature)
            model.send(HeatPumpAction.DecreaseTemperature)
        }

        model.send(HeatPumpAction.IncreaseTemperature)
        advanceUntilIdle()

        assertEquals(listOf(21.0), requests)
        assertNull(model.uiState.pendingTargetTemperature)
    }

    @Test
    fun `failed queued command restores latest confirmed temperature and allows retry`() = runTest(dispatcher) {
        val model = viewModel()
        onRequest = { target ->
            if (target == 21.0) {
                repeat(3) { model.send(HeatPumpAction.IncreaseTemperature) }
            } else {
                throw IllegalStateException("Device unavailable")
            }
        }

        model.send(HeatPumpAction.IncreaseTemperature)
        advanceUntilIdle()

        assertEquals(listOf(21.0, 24.0), requests)
        assertEquals(21.0, model.uiState.targetTemperature, 0.0)
        assertNull(model.uiState.pendingTargetTemperature)
        assertNull(model.uiState.pendingAction)
        assertFalse(model.uiState.isBusy)
        assertEquals("Device unavailable", model.uiState.errorMessage)
        onRequest = {}
        model.send(HeatPumpAction.IncreaseTemperature)
        advanceUntilIdle()
        assertEquals(22.0, model.uiState.targetTemperature, 0.0)
    }

    @Test
    fun `rapid taps respect normal and maintenance limits`() = runTest(dispatcher) {
        for ((minimum, maximum, maintenance) in listOf(Triple(16.0, 30.0, false), Triple(8.0, 15.0, true))) {
            val model = viewModel(maximum - 1, maintenance)
            repeat(5) { model.send(HeatPumpAction.IncreaseTemperature) }
            assertEquals(maximum, model.uiState.pendingTargetTemperature)
            model.send(HeatPumpAction.DecreaseTemperature)
            assertEquals(maximum - 1, model.uiState.withPendingCommands().targetTemperature, 0.0)
            repeat(20) { model.send(HeatPumpAction.DecreaseTemperature) }
            assertEquals(minimum, model.uiState.pendingTargetTemperature)
            advanceUntilIdle()
            assertEquals(minimum, model.uiState.targetTemperature, 0.0)
        }
    }

    @Test
    fun `mixed controls queue in tap order and keep all pending selections visible`() = runTest(dispatcher) {
        val model = viewModel()
        val cool = snapshot(21.0).copy(mode = OperatingMode.COOL)
        val fan = cool.copy(fanSpeed = FanSpeed.THREE)
        val warmer = fan.copy(targetTemperature = 23.0)
        val quiet = warmer.copy(isQuietOperation = true)
        val responses = ArrayDeque(listOf(snapshot(21.0), cool, fan, warmer, quiet))
        onControl = { responses.removeFirst() }
        onRequest = { target ->
            if (target == 21.0) {
                model.send(HeatPumpAction.SelectMode(OperatingMode.COOL))
                model.send(HeatPumpAction.SelectFanSpeed(FanSpeed.THREE))
                repeat(2) { model.send(HeatPumpAction.IncreaseTemperature) }
                model.send(HeatPumpAction.ToggleQuietOperation)
                val displayed = model.uiState.withPendingCommands()
                assertEquals(OperatingMode.COOL, displayed.mode)
                assertEquals(FanSpeed.THREE, displayed.fanSpeed)
                assertEquals(23.0, displayed.targetTemperature, 0.0)
                assertTrue(displayed.isQuietOperation)
                assertEquals(5, model.uiState.pendingCommands.size)
                assertTrue(model.uiState.statusMessage.contains("4 queued"))
            }
        }

        model.send(HeatPumpAction.IncreaseTemperature)
        advanceUntilIdle()

        assertEquals(listOf(
            mapOf("temperatureSet" to 21.0),
            mapOf("operate" to 1, "operationMode" to 2),
            mapOf("ecoMode" to 0, "fanSpeed" to 3),
            mapOf("temperatureSet" to 23.0),
            mapOf("ecoMode" to 2),
        ), commands)
        assertEquals(OperatingMode.COOL, model.uiState.mode)
        assertEquals(FanSpeed.THREE, model.uiState.fanSpeed)
        assertEquals(23.0, model.uiState.targetTemperature, 0.0)
        assertTrue(model.uiState.isQuietOperation)
        assertTrue(model.uiState.pendingCommands.isEmpty())
        assertFalse(model.uiState.isBusy)
    }

    @Test
    fun `repeated power and advanced toggles queue their selected on and off values`() = runTest(dispatcher) {
        val model = viewModel()
        for (action in listOf(
            HeatPumpAction.ToggleQuietOperation,
            HeatPumpAction.TogglePowerfulOperation,
            HeatPumpAction.ToggleNanoeX,
            HeatPumpAction.ToggleInsideCleaning,
            HeatPumpAction.ToggleFireplace,
            HeatPumpAction.TogglePower,
        )) {
            model.send(action)
            model.send(action)
        }
        val displayed = model.uiState.withPendingCommands()
        assertTrue(displayed.isPoweredOn)
        assertFalse(displayed.isQuietOperation)
        assertFalse(displayed.isPowerfulOperation)
        assertFalse(displayed.isNanoeXOn)
        assertFalse(displayed.isInsideCleaningOn)
        assertFalse(displayed.isFireplaceOn)
        assertEquals(12, model.uiState.pendingCommands.size)

        advanceUntilIdle()

        assertEquals(listOf(
            mapOf("ecoMode" to 2), mapOf("ecoMode" to 0),
            mapOf("ecoMode" to 1), mapOf("ecoMode" to 0),
            mapOf("nanoe" to 2), mapOf("nanoe" to 1),
            mapOf("insideCleaning" to 2), mapOf("insideCleaning" to 1),
            mapOf("fireplace" to 2), mapOf("fireplace" to 1),
            mapOf("operate" to 0), mapOf("operate" to 1),
        ), commands)
        assertTrue(model.uiState.pendingCommands.isEmpty())
    }

    @Test
    fun `queued nanoe toggles start and stop standalone operation from power off`() = runTest(dispatcher) {
        val model = viewModel(poweredOn = false)
        model.send(HeatPumpAction.ToggleNanoeX)
        assertTrue(model.uiState.withPendingCommands().isPoweredOn)
        assertTrue(model.uiState.withPendingCommands().isNanoeStandalone)
        assertEquals(OperatingMode.FAN, model.uiState.withPendingCommands().mode)
        model.send(HeatPumpAction.ToggleNanoeX)
        assertFalse(model.uiState.withPendingCommands().isPoweredOn)
        assertFalse(model.uiState.withPendingCommands().isNanoeXOn)
        assertFalse(model.uiState.withPendingCommands().isNanoeStandalone)

        advanceUntilIdle()

        assertEquals(listOf(
            mapOf("operate" to 1, "operationMode" to 5, "nanoe" to 2),
            mapOf("operate" to 0, "nanoe" to 1),
        ), commands)
    }

    @Test
    fun `queued airflow commands preserve pending selections on the other axis`() = runTest(dispatcher) {
        val model = viewModel()
        model.send(HeatPumpAction.SelectAirflowMode(AirflowAxis.VERTICAL, AirflowMode.SWING))
        model.send(HeatPumpAction.SelectAirflowPosition(AirflowAxis.HORIZONTAL, AirflowPosition.FOUR))
        model.send(HeatPumpAction.SelectAirflowPosition(AirflowAxis.VERTICAL, AirflowPosition.TWO))
        val displayed = model.uiState.withPendingCommands()
        assertEquals(AirflowMode.FIXED, displayed.verticalAirflowMode)
        assertEquals(AirflowMode.FIXED, displayed.horizontalAirflowMode)
        assertEquals(AirflowPosition.TWO, displayed.verticalAirflowPosition)
        assertEquals(AirflowPosition.FOUR, displayed.horizontalAirflowPosition)
        model.send(HeatPumpAction.SelectAirflowMode(AirflowAxis.VERTICAL, AirflowMode.AUTO))
        model.send(HeatPumpAction.SelectAirflowMode(AirflowAxis.HORIZONTAL, AirflowMode.AUTO))

        advanceUntilIdle()

        assertEquals(listOf(
            mapOf("fanAutoMode" to 3, "airSwingUD" to 5),
            mapOf("fanAutoMode" to 1, "airSwingLR" to 4),
            mapOf("fanAutoMode" to 1, "airSwingUD" to 4),
            mapOf("fanAutoMode" to 2),
            mapOf("fanAutoMode" to 0),
        ), commands)
    }

    @Test
    fun `queued maintenance heating changes temperature limits and restores normal target`() = runTest(dispatcher) {
        val model = viewModel()
        model.send(HeatPumpAction.ToggleMaintenanceHeating)
        repeat(2) { model.send(HeatPumpAction.IncreaseTemperature) }
        assertEquals(10.0, model.uiState.withPendingCommands().targetTemperature, 0.0)
        assertEquals(15.0, model.uiState.withPendingCommands().maximumTargetTemperature, 0.0)
        model.send(HeatPumpAction.ToggleMaintenanceHeating)
        model.send(HeatPumpAction.IncreaseTemperature)
        assertEquals(21.0, model.uiState.withPendingCommands().targetTemperature, 0.0)
        assertFalse(model.uiState.withPendingCommands().isMaintenanceHeating)

        advanceUntilIdle()

        assertEquals(listOf(
            mapOf("operate" to 1, "operationMode" to 3, "temperatureSet" to 8.0),
            mapOf("temperatureSet" to 10.0),
            mapOf("operate" to 1, "operationMode" to 3, "temperatureSet" to 20.0),
            mapOf("temperatureSet" to 21.0),
        ), commands)
    }

    @Test
    fun `failure clears remaining mixed commands and retains the latest confirmed state`() = runTest(dispatcher) {
        val model = viewModel()
        val cool = snapshot(20.0).copy(mode = OperatingMode.COOL)
        onControl = { parameters ->
            if ("fanSpeed" in parameters) throw IllegalStateException("Device unavailable")
            cool
        }
        model.send(HeatPumpAction.SelectMode(OperatingMode.COOL))
        model.send(HeatPumpAction.SelectFanSpeed(FanSpeed.FIVE))
        model.send(HeatPumpAction.ToggleQuietOperation)
        advanceUntilIdle()

        assertEquals(listOf(
            mapOf("operate" to 1, "operationMode" to 2),
            mapOf("ecoMode" to 0, "fanSpeed" to 5),
        ), commands)
        assertEquals(OperatingMode.COOL, model.uiState.mode)
        assertEquals(FanSpeed.AUTO, model.uiState.fanSpeed)
        assertFalse(model.uiState.isQuietOperation)
        assertEquals("Device unavailable", model.uiState.errorMessage)
        assertTrue(model.uiState.pendingCommands.isEmpty())
        assertFalse(model.uiState.isBusy)

        onControl = { cool.copy(isQuietOperation = true) }
        model.send(HeatPumpAction.ToggleQuietOperation)
        advanceUntilIdle()
        assertTrue(model.uiState.isQuietOperation)
        assertNull(model.uiState.errorMessage)
    }

    @Test
    fun `queued commands wait for the active network response`() = runTest(dispatcher) {
        val model = viewModel()
        val modeParameters = mapOf("operate" to 1, "operationMode" to 2)
        var response: Continuation<ComfortCloudSnapshot>? = null
        doAnswer { invocation ->
            commands += modeParameters
            @Suppress("UNCHECKED_CAST")
            response = invocation.rawArguments.last() as Continuation<ComfortCloudSnapshot>
            COROUTINE_SUSPENDED
        }.`when`(client).sendControl(modeParameters)
        model.send(HeatPumpAction.SelectMode(OperatingMode.COOL))
        runCurrent()
        model.send(HeatPumpAction.SelectFanSpeed(FanSpeed.THREE))
        model.send(HeatPumpAction.ToggleQuietOperation)
        runCurrent()

        assertEquals(listOf(modeParameters), commands)
        assertEquals(3, model.uiState.pendingCommands.size)
        assertEquals(FanSpeed.THREE, model.uiState.withPendingCommands().fanSpeed)
        assertTrue(model.uiState.withPendingCommands().isQuietOperation)
        val cool = snapshot(20.0).copy(mode = OperatingMode.COOL)
        onControl = { parameters ->
            // The first acknowledgement must not erase the queued controls.
            assertEquals(OperatingMode.COOL, model.uiState.withPendingCommands().mode)
            assertTrue(model.uiState.withPendingCommands().isQuietOperation)
            cool.copy(fanSpeed = FanSpeed.THREE, isQuietOperation = parameters["ecoMode"] == 2)
        }
        response!!.resume(cool)
        advanceUntilIdle()

        assertEquals(listOf(
            modeParameters,
            mapOf("ecoMode" to 0, "fanSpeed" to 3),
            mapOf("ecoMode" to 2),
        ), commands)
        assertTrue(model.uiState.isQuietOperation)
        assertFalse(model.uiState.isBusy)
    }

    @Test
    fun `refresh is reported until the new status arrives`() = runTest(dispatcher) {
        val model = viewModel()
        `when`(client.refreshSnapshot()).thenReturn(snapshot(23.0))

        model.refresh()

        assertTrue(model.uiState.isRefreshing)
        advanceUntilIdle()
        assertFalse(model.uiState.isRefreshing)
        assertEquals(23.0, model.uiState.targetTemperature, 0.0)
    }

    @Test
    fun `failed refresh stops reporting progress`() = runTest(dispatcher) {
        val model = viewModel()
        `when`(client.refreshSnapshot()).thenThrow(IllegalStateException("No network"))

        model.refresh()
        advanceUntilIdle()

        assertFalse(model.uiState.isRefreshing)
        assertEquals(SyncStatus.OFFLINE, model.uiState.syncStatus)
    }

    private suspend fun viewModel(
        temperature: Double = 20.0,
        maintenance: Boolean = false,
        poweredOn: Boolean = true,
    ): HeatPumpViewModel {
        var confirmed = snapshot(temperature, maintenance).copy(isPoweredOn = poweredOn)
        `when`(client.cachedSnapshot).thenReturn(confirmed)
        `when`(client.sendControl(anyMap<String, Number>())).thenAnswer { invocation ->
            val parameters = invocation.getArgument<Map<String, Number>>(0)
            commands += parameters
            parameters["temperatureSet"]?.toDouble()?.let { target ->
                requests += target
                onRequest(target)
            }
            confirmed = onControl(parameters) ?: confirmed.copy(
                targetTemperature = parameters["temperatureSet"]?.toDouble() ?: confirmed.targetTemperature,
            )
            confirmed
        }
        return HeatPumpViewModel(client)
    }

    private fun snapshot(temperature: Double, maintenance: Boolean = false) = ComfortCloudSnapshot(
        device = ComfortCloudDevice("test-device", "Living room", "CS-HZ35ZKE"),
        isPoweredOn = true,
        mode = OperatingMode.HEAT,
        fanSpeed = FanSpeed.AUTO,
        verticalAirflowMode = AirflowMode.AUTO,
        verticalAirflowPosition = AirflowPosition.THREE,
        horizontalAirflowMode = AirflowMode.AUTO,
        horizontalAirflowPosition = AirflowPosition.THREE,
        roomTemperature = 20.0,
        outsideTemperature = 5.0,
        targetTemperature = temperature,
        isQuietOperation = false,
        isPowerfulOperation = false,
        isNanoeXOn = false,
        isNanoeStandalone = false,
        isInsideCleaningOn = false,
        isFireplaceOn = false,
        isMaintenanceHeating = maintenance,
        timestampEpochMillis = 1L,
    )
}
