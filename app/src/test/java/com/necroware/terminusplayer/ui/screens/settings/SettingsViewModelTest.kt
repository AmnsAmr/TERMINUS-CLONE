package com.necroware.terminusplayer.ui.screens.settings

import android.content.Context
import com.necroware.terminusplayer.data.model.ServerConnectionResult
import com.necroware.terminusplayer.data.prefs.SystemPowerSaverState
import com.necroware.terminusplayer.data.prefs.UserPreferences
import com.necroware.terminusplayer.data.prefs.UserPreferencesRepository
import com.necroware.terminusplayer.data.repository.MusicRepository
import com.necroware.terminusplayer.data.repository.enrichment.MetadataEnrichmentRepository
import com.necroware.terminusplayer.data.updater.AppUpdateRepository
import com.necroware.terminusplayer.data.updater.UpdateState
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    private lateinit var context: Context
    private lateinit var repository: MusicRepository
    private lateinit var preferencesRepository: UserPreferencesRepository
    private lateinit var powerSaverState: SystemPowerSaverState
    private lateinit var updateRepository: AppUpdateRepository
    private lateinit var enrichmentRepository: MetadataEnrichmentRepository

    private lateinit var viewModel: SettingsViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        context = mockk(relaxed = true)
        repository = mockk(relaxed = true)
        preferencesRepository = mockk(relaxed = true)
        powerSaverState = mockk(relaxed = true)
        updateRepository = mockk(relaxed = true)
        enrichmentRepository = mockk(relaxed = true)

        every { preferencesRepository.preferences } returns MutableStateFlow(UserPreferences())
        every { updateRepository.updateState } returns MutableStateFlow(UpdateState.Idle)
        every { powerSaverState.enabled } returns MutableStateFlow(false)
        every { enrichmentRepository.fingerprintingAvailability() } returns (false to "Native Chromaprint library is not bundled in this build")
        every { enrichmentRepository.observePendingReviewSuggestions() } returns MutableStateFlow(emptyList())

        viewModel = SettingsViewModel(
            context = context,
            repository = repository,
            preferencesRepository = preferencesRepository,
            powerSaverState = powerSaverState,
            updateRepository = updateRepository,
            enrichmentRepository = enrichmentRepository
        )
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun blankServerSettingsSavesInputAndEmitsValidationErrorWithoutTesting() = runTest(testDispatcher) {
        viewModel.setServerSettings("   ", "user", "pass")
        advanceUntilIdle()

        coVerify { preferencesRepository.setNavidromeSettings("", "user", "pass") }
        coVerify(exactly = 0) { repository.testServerConnection(any(), any(), any()) }

        val status = viewModel.serverTestStatus.value
        assertTrue(status is ServerTestStatus.Error)
        assertEquals("Server URL, username, and password are required.", (status as ServerTestStatus.Error).message)
    }

    @Test
    fun successfulConnectionSavesSettingsAndRetriesPendingSync() = runTest(testDispatcher) {
        coEvery {
            repository.testServerConnection("https://music.example.com", "alice", "secret")
        } returns ServerConnectionResult.Success(latencyMs = 42L, version = "1.16.1")

        viewModel.setServerSettings("https://music.example.com ", "alice ", "secret ")
        advanceUntilIdle()

        coVerify { preferencesRepository.setNavidromeSettings("https://music.example.com", "alice", "secret") }
        coVerify { repository.testServerConnection("https://music.example.com", "alice", "secret") }
        coVerify { repository.retryPendingPlaylistSync() }

        val status = viewModel.serverTestStatus.value
        assertTrue(status is ServerTestStatus.Success)
        val success = status as ServerTestStatus.Success
        assertEquals(42L, success.latencyMs)
        assertEquals("1.16.1", success.version)
    }

    @Test
    fun failedConnectionSavesSettingsAndEmitsErrorWithoutSyncing() = runTest(testDispatcher) {
        coEvery {
            repository.testServerConnection("https://music.example.com", "alice", "wrong-pass")
        } returns ServerConnectionResult.Error("HTTP 401: Invalid username or password.")

        viewModel.setServerSettings("https://music.example.com", "alice", "wrong-pass")
        advanceUntilIdle()

        coVerify { preferencesRepository.setNavidromeSettings("https://music.example.com", "alice", "wrong-pass") }
        coVerify { repository.testServerConnection("https://music.example.com", "alice", "wrong-pass") }
        coVerify(exactly = 0) { repository.retryPendingPlaylistSync() }

        val status = viewModel.serverTestStatus.value
        assertTrue(status is ServerTestStatus.Error)
        assertEquals("HTTP 401: Invalid username or password.", (status as ServerTestStatus.Error).message)
    }

    @Test
    fun clearServerTestStatusResetsToIdle() = runTest(testDispatcher) {
        coEvery {
            repository.testServerConnection(any(), any(), any())
        } returns ServerConnectionResult.Error("Error")

        viewModel.setServerSettings("https://example.com", "u", "p")
        advanceUntilIdle()
        assertTrue(viewModel.serverTestStatus.value is ServerTestStatus.Error)

        viewModel.clearServerTestStatus()
        assertEquals(ServerTestStatus.Idle, viewModel.serverTestStatus.value)
    }
}
