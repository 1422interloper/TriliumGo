package interloper.io.triliumgo.ui

import interloper.io.triliumgo.FakeAccounts
import interloper.io.triliumgo.FakeScheduler
import interloper.io.triliumgo.account.ConnectResult
import interloper.io.triliumgo.account.ServerProbe
import interloper.io.triliumgo.sync.net.SyncException.Reason
import interloper.io.triliumgo.ui.connect.ConnectViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val accounts = FakeAccounts()
    private val scheduler = FakeScheduler()

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `the server is probed once typing pauses`() = runTest(dispatcher) {
        val vm = ConnectViewModel(accounts, scheduler)
        vm.onUrlChange("notes.exa")
        advanceTimeBy(300)
        vm.onUrlChange("notes.example.com")
        advanceUntilIdle()

        assertEquals(listOf("notes.example.com"), accounts.probed)
        assertEquals(ServerProbe.Compatible(41), vm.state.value.probe)
        assertFalse(vm.state.value.probing)
    }

    @Test
    fun `connect needs a url and a password`() = runTest(dispatcher) {
        val vm = ConnectViewModel(accounts, scheduler)
        assertFalse(vm.state.value.canConnect)
        vm.onUrlChange("notes.example.com")
        assertFalse(vm.state.value.canConnect)
        vm.onPasswordChange("hunter2")
        assertTrue(vm.state.value.canConnect)
    }

    @Test
    fun `a successful connect schedules sync and forgets the password`() = runTest(dispatcher) {
        val vm = ConnectViewModel(accounts, scheduler)
        vm.onUrlChange("notes.example.com")
        vm.onPasswordChange("hunter2")
        vm.onTotpChange("12 34-56")
        vm.connect()
        advanceUntilIdle()

        assertEquals(Triple("notes.example.com", "hunter2", "123456"), accounts.connects.single())
        assertTrue(vm.state.value.connected)
        assertEquals("", vm.state.value.password)
        assertEquals(1, scheduler.scheduled)
    }

    @Test
    fun `a required two-factor code is asked for`() = runTest(dispatcher) {
        accounts.connectResult = ConnectResult.Failed(Reason.TOTP_REQUIRED, "TOTP required")
        val vm = ConnectViewModel(accounts, scheduler)
        vm.onUrlChange("notes.example.com")
        vm.onPasswordChange("hunter2")
        vm.connect()
        advanceUntilIdle()

        assertTrue(vm.state.value.totpNeeded)
        assertTrue(vm.state.value.error!!.contains("two-factor"))
        assertFalse(vm.state.value.connected)
        assertEquals(0, scheduler.scheduled)
    }

    @Test
    fun `typing clears the error`() = runTest(dispatcher) {
        accounts.connectResult = ConnectResult.Failed(Reason.WRONG_PASSWORD, "Incorrect password")
        val vm = ConnectViewModel(accounts, scheduler)
        vm.onUrlChange("notes.example.com")
        vm.onPasswordChange("wrong")
        vm.connect()
        advanceUntilIdle()
        assertEquals("Wrong password.", vm.state.value.error)

        vm.onPasswordChange("right")
        assertNull(vm.state.value.error)
    }

    @Test
    fun `a server without notes cannot be connected`() = runTest(dispatcher) {
        accounts.probeResult = ServerProbe.NotSetUp
        val vm = ConnectViewModel(accounts, scheduler)
        vm.onUrlChange("notes.example.com")
        vm.onPasswordChange("hunter2")
        advanceUntilIdle()
        assertFalse(vm.state.value.canConnect)
    }
}
