// SPDX-License-Identifier: GPL-3.0-only
// SPDX-FileCopyrightText: 2026 pcontacts contributors

package io.pcontacts.app.auth

import android.accounts.AccountAuthenticatorResponse
import android.accounts.AccountManager
import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.pcontacts.app.account.PROTON_ACCOUNT_TYPE
import io.pcontacts.app.account.RemovedAccountCleanup
import io.pcontacts.app.advisories.AdvisoryBootstrap
import io.pcontacts.app.logging.AndroidLogcatSink
import io.pcontacts.app.permissions.ContactsPermissionState
import io.pcontacts.app.permissions.ContactsPermissionStatus
import io.pcontacts.app.settings.DeGoogledRomsActivity
import io.pcontacts.app.settings.DependenciesActivity
import io.pcontacts.app.settings.DependencyAuditAsset
import io.pcontacts.app.settings.REPOSITORY_URL
import io.pcontacts.app.settings.startActivityIfAvailable
import io.pcontacts.app.ui.PcontactsTheme
import io.pcontacts.app.verification.HumanVerificationActivity
import io.pcontacts.core.logging.RedactingLogger
import io.pcontacts.core.storage.SharedPreferencesUserPreferences
import io.pcontacts.core.sync.AuthBootstrap
import io.pcontacts.core.sync.auth.LoginResult
import io.pcontacts.core.sync.auth.SrpLoginOrchestrator
import io.pcontacts.feature.onboarding.LoginScreen
import io.pcontacts.feature.onboarding.LoginUiState
import io.pcontacts.feature.onboarding.LoginViewModel
import io.pcontacts.feature.onboarding.SecondPasswordScreen
import io.pcontacts.feature.onboarding.TwoFactorScreen
import io.pcontacts.feature.settings.AppTopBar
import io.pcontacts.feature.settings.AuditIndicator
import io.pcontacts.feature.settings.NotAffiliated
import io.pcontacts.feature.settings.ScreenshotSwitch
import io.pcontacts.feature.settings.SignInFooter
import io.pcontacts.feature.settings.SignInNotices
import kotlinx.coroutines.CancellationException

/**
 * AccountAuthenticator's addAccount Intent target. The system Settings →
 * Accounts → Add Account flow lands here; on success we register the
 * Android `Account` and signal completion back to AccountManager via the
 * AccountAuthenticatorResponse so the framework returns the user to
 * Settings without our process having to navigate it manually.
 *
 * Holds both LoginScreen and TwoFactorScreen behind the same
 * LoginViewModel — TOTP is a sub-state of the same flow, not a separate
 * Activity. The ViewModel survives configuration changes (rotation)
 * so in-flight SRP/2FA state is preserved.
 */
class LoginActivity : ComponentActivity() {

    private val orchestrator by lazy {
        AuthBootstrap.createLoginOrchestrator(this, logSink = AndroidLogcatSink())
    }
    private val viewModel: LoginViewModel by viewModels {
        LoginViewModel.Factory(
            attemptLogin = signInAfterCleanup(orchestrator),
            submitTotp = orchestrator::submitTwoFactorCode,
            retryKeyDerivation = orchestrator::retryKeyDerivation,
            // A sign-in that finished but never got its account is wiped like an unfinished one.
            abortLogin = { orchestrator.abort(accountRegistered = hasProtonAccount()) },
            submitSecondPassword = orchestrator::submitSecondPassword
        )
    }
    private var response: AccountAuthenticatorResponse? = null

    // Receives the result of the HV WebView Activity. RESULT_OK means
    // the JS bridge wrote a verification token to SecretStore; the view
    // model then re-runs /auth (credentials phase), returns to the TOTP
    // screen for a fresh code (2FA phase) or resumes key derivation on
    // the kept session (after the code was accepted), all now carrying
    // the HV headers. Anything else (back-button, ESC) means the user
    // gave up — reset the VM to Idle instead of looping into the captcha.
    private val humanVerificationLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                viewModel.retryAfterVerification()
            } else {
                viewModel.reset()
            }
        }

    private fun hasProtonAccount(): Boolean =
        AccountManager.get(this).getAccountsByType(PROTON_ACCOUNT_TYPE).isNotEmpty()

    private var screenshotsAllowed by mutableStateOf(false)

    /**
     * The password, the second password and the 2FA code are typed here, so the screen is kept
     * out of screenshots, screen recordings, casts and the recents thumbnail (review 2026-12-24)
     * unless the user allows captures, to report an error they cannot get past. The switch is in
     * this screen's own menu: Settings cannot be reached without signing in.
     */
    private fun applyScreenshotPolicy(allowed: Boolean) {
        screenshotsAllowed = allowed
        if (allowed) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    internal fun setScreenshotsAllowed(allowed: Boolean) {
        SharedPreferencesUserPreferences(this).signInScreenshotsAllowed = allowed
        applyScreenshotPolicy(allowed)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyScreenshotPolicy(SharedPreferencesUserPreferences(this).signInScreenshotsAllowed)
        response = extractAuthenticatorResponse()
        if (hasProtonAccount()) {
            // One account at a time (ADR-0004, 2026-12-24). The view model is not created, so
            // nothing aborts a sign-in that never began and the live session stays as it is.
            response?.onError(AccountManager.ERROR_CODE_UNSUPPORTED_OPERATION, "already signed in")
            response = null
            finish()
            return
        }
        // No account, so whatever is stored was left by one removed in Android's settings.
        if (savedInstanceState == null) RemovedAccountCleanup.start(applicationContext, accountName = null)
        val audit = signedOutAudit()
        val storageUpgradeNotice = SharedPreferencesUserPreferences(this).secretsStorageUpgraded
        val contactsAccess = ContactsPermissionState.check(this, false) == ContactsPermissionStatus.GRANTED

        setContent {
            PcontactsTheme {
                // The same shell as the app's first screen, so signing in looks like the screen that follows.
                val screenshots = ScreenshotSwitch(screenshotsAllowed, ::setScreenshotsAllowed)
                Scaffold(topBar = { AppTopBar(audit, ::openRepository, screenshots) }) { padding ->
                    val state by viewModel.uiState.collectAsStateWithLifecycle()
                    var shown by remember { mutableStateOf(SignInStep.CREDENTIALS) }
                    val step = signInStep(state, viewModel.onSecondPasswordStep, shown)
                    SideEffect { shown = step }
                    when (step) {
                        SignInStep.SECOND_PASSWORD -> SecondPasswordScreen(
                            viewModel = viewModel,
                            onSuccess = { _, username -> finishWithAccount(username) },
                            onCancel = { viewModel.reset() },
                            onHumanVerificationRequired = { url -> launchHumanVerification(url) },
                            modifier = Modifier.padding(padding),
                            footer = { NotAffiliated(Modifier.padding(bottom = 16.dp)) }
                        )
                        SignInStep.TWO_FACTOR -> TwoFactorScreen(
                            viewModel = viewModel,
                            onSuccess = { _, username -> finishWithAccount(username) },
                            onCancel = { viewModel.reset() },
                            onHumanVerificationRequired = { url -> launchHumanVerification(url) },
                            modifier = Modifier.padding(padding),
                            footer = { NotAffiliated(Modifier.padding(bottom = 16.dp)) }
                        )
                        SignInStep.CREDENTIALS -> LoginScreen(
                            viewModel = viewModel,
                            onSuccess = { _, username -> finishWithAccount(username) },
                            onTwoFactorRequired = { /* handled by state-driven branch */ },
                            onHumanVerificationRequired = { url -> launchHumanVerification(url) },
                            modifier = Modifier.padding(padding),
                            notices = { SignInNotices(storageUpgradeNotice) },
                            footer = { SignInFooter(contactsAccess, ::openDeGoogledRoms) }
                        )
                    }
                }
            }
        }
    }

    /** The dependency audit badge as the signed-out first screen shows it (ADR-0024). */
    private fun signedOutAudit(): AuditIndicator {
        val runtime = AdvisoryBootstrap.state(this)
        val status = if (runtime.enabled) DependencyAuditAsset.load(this).withRuntime(runtime).status else null
        return AuditIndicator(status) { startActivity(Intent(this, DependenciesActivity::class.java)) }
    }

    private fun openRepository() {
        startActivityIfAvailable(Intent(Intent.ACTION_VIEW, REPOSITORY_URL.toUri()))
    }

    private fun openDeGoogledRoms() {
        startActivity(Intent(this, DeGoogledRomsActivity::class.java))
    }

    private fun launchHumanVerification(url: String?) {
        if (url == null) {
            // [U] A 9001 that names no verification method at all, or a stale
            // captcha token (Code 12087): nothing to show, reset so the next
            // tap starts over. A 9001 offering only methods this app cannot
            // answer never gets here — it is a failure with its own message.
            viewModel.reset()
            return
        }
        val intent = Intent(this, HumanVerificationActivity::class.java)
            .putExtra(HumanVerificationActivity.EXTRA_URL, url)
        humanVerificationLauncher.launch(intent)
    }

    override fun finish() {
        if (response != null) {
            response?.onError(AccountManager.ERROR_CODE_CANCELED, "Login cancelled")
            response = null
        }
        super.finish()
    }

    private fun finishWithAccount(username: String) {
        // The one-time re-login after the 2.0 secret-store upgrade is done.
        SharedPreferencesUserPreferences(this).secretsStorageUpgraded = false
        ProtonAccountRegistrar.register(
            context = this,
            username = username,
            logger = RedactingLogger(tag = "Login", sink = AndroidLogcatSink())
        )
        response?.onResult(
            Bundle().apply {
                putString(AccountManager.KEY_ACCOUNT_NAME, username)
                putString(AccountManager.KEY_ACCOUNT_TYPE, PROTON_ACCOUNT_TYPE)
            }
        )
        response = null
        finish()
    }

    @Suppress("DEPRECATION")
    private fun extractAuthenticatorResponse(): AccountAuthenticatorResponse? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(
                AccountManager.KEY_ACCOUNT_AUTHENTICATOR_RESPONSE,
                AccountAuthenticatorResponse::class.java
            )
        } else {
            intent.getParcelableExtra(AccountManager.KEY_ACCOUNT_AUTHENTICATOR_RESPONSE)
        }
}

internal enum class SignInStep { CREDENTIALS, TWO_FACTOR, SECOND_PASSWORD }

/**
 * The step to show for [state]. Success stays on [shown], the step it happened on, whose screen
 * finishes the activity: falling back to the sign-in form for that last frame made the empty
 * form flash after the 2FA code or the second password.
 */
internal fun signInStep(state: LoginUiState, onSecondPasswordStep: Boolean, shown: SignInStep): SignInStep = when {
    state is LoginUiState.Success -> shown
    isSecondPasswordStep(state, onSecondPasswordStep) -> SignInStep.SECOND_PASSWORD
    isTwoFactorStep(state) -> SignInStep.TWO_FACTOR
    else -> SignInStep.CREDENTIALS
}

/** The second-password step of two-password mode; a captcha raised there resumes on it. */
private fun isSecondPasswordStep(state: LoginUiState, onSecondPasswordStep: Boolean): Boolean = when (state) {
    is LoginUiState.SecondPasswordRequired,
    is LoginUiState.SecondPasswordSubmitting,
    is LoginUiState.SecondPasswordFailed -> true
    is LoginUiState.KeyDerivationHumanVerificationRequired -> onSecondPasswordStep
    else -> false
}

private fun isTwoFactorStep(state: LoginUiState): Boolean = when (state) {
    is LoginUiState.TwoFactorRequired,
    is LoginUiState.TwoFactorSubmitting,
    is LoginUiState.TwoFactorHumanVerificationRequired,
    is LoginUiState.KeyDerivationHumanVerificationRequired,
    is LoginUiState.TwoFactorFailed -> true
    else -> false
}

/**
 * A sign-in that begins only once what a removed account left behind is gone (ADR-0004,
 * 2026-12-24): the wipe must not run under the session this sign-in stores.
 */
private fun signInAfterCleanup(orchestrator: SrpLoginOrchestrator): suspend (String, CharArray) -> LoginResult =
    { username, password ->
        try {
            RemovedAccountCleanup.await()
        } catch (e: CancellationException) {
            password.fill('\u0000')
            throw e
        }
        orchestrator.login(username, password)
    }
