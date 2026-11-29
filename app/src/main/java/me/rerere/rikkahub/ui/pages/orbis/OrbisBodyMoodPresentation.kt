package me.rerere.rikkahub.ui.pages.orbis

import android.animation.ValueAnimator
import android.os.SystemClock
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.orbis.body.OrbisBody
import me.rerere.rikkahub.data.orbis.observation.recordThemeReturnObservation
import me.rerere.rikkahub.data.orbis.theme.*
import me.rerere.rikkahub.ui.components.message.LocalThemeVisualTransition
import me.rerere.rikkahub.ui.components.message.rememberThemeVisualTransition

private data class BodyMoodSelectionInput(val allowed: Boolean, val follow: ThemeBodyFollow,
    val paused: Boolean, val anchor: ThemeBodyManualAnchor?, val expression: ThemeRef?)
private data class LiveBodyThemeSample(val selection: ThemeBodySelection? = null, val fresh: Boolean = false,
    val input: BodyMoodSelectionInput? = null, val definitionVersion: Int? = null)
private data class ResolvedBodyTheme(val ref: ThemeRef?, val theme: ChatTheme?)

/** Only the current chat owns a live projection. No automatic choice is stored in the owner cache. */
@Composable internal fun OrbisBodyMoodPresentation(
    owner: String, conversation: String?, bodyEnabled: Boolean, store: ThemeRepository,
    presentation: ThemePresentation, content: @Composable (ChatTheme?, EmotionDisplay) -> Unit,
) = key(owner, conversation) {
    val state = presentation.state
    if (state == null) {
        content(presentation.theme, presentation.emotion)
    } else {
    val context = LocalContext.current
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val focused = LocalWindowInfo.current.isWindowFocused
    val foreground = conversation != null && focused && lifecycle.isAtLeast(Lifecycle.State.RESUMED)
    val needsBody = conversation != null && bodyEnabled && state.allowMoodEffects &&
        state.bodyFollow.enabled && !state.bodyFollowPaused && state.bodyFollow.bindings.isNotEmpty()
    val holdTracker = remember(owner, conversation) { ThemeBodyHoldTracker() }
    // Drafts, preferences and the base design do not invalidate a continuously held rule.
    val selectionInput = BodyMoodSelectionInput(state.allowMoodEffects, state.bodyFollow,
        state.bodyFollowPaused, state.bodyManualAnchor, state.expression)
    var displayed by remember { mutableStateOf(LiveBodyThemeSample()) }
    val live by produceState(LiveBodyThemeSample(fresh = !needsBody), owner, conversation,
        needsBody, foreground, selectionInput) {
        // A dialog/window blur freezes an already drawn design, never a pending candidate.
        // Relevant state changes invalidate that picture, so manual expression remains immediate.
        val retained = displayed.takeIf { it.input == selectionInput }
        value = LiveBodyThemeSample(retained?.selection, fresh = !needsBody, input = selectionInput,
            definitionVersion = retained?.definitionVersion)
        if (!needsBody || !foreground) holdTracker.reset()
        if (needsBody && foreground && conversation != null) {
            try {
                var carriedBinding = retained?.selection?.takeIf { it.source == "body" }?.bindingId
                val repo = withContext(Dispatchers.IO) { OrbisBody.open(context, owner) }
                // Body events interrupt immediately. A monotonic deadline also matures a
                // continuously matching rule without requiring another message or event.
                repo.state.collectLatest {
                    while (isActive) {
                        val sample = withContext(Dispatchers.IO) {
                            bodyThemeSample(conversation, repo.viewSnapshot(), enabled = true)
                        }
                        val held = holdTracker.update(owner, state, sample, SystemClock.elapsedRealtime())
                        carriedBinding = carriedBinding?.takeIf { id ->
                            sample.definitionVersion == retained?.definitionVersion &&
                                state.matchingBodyBindings(sample).any { it.id == id }
                        }
                        val selection = if (carriedBinding == null) held.selection else
                            state.selectBodyExpression(sample, setOfNotNull(held.selection.bindingId, carriedBinding))
                        value = LiveBodyThemeSample(selection, fresh = true, input = selectionInput,
                            definitionVersion = sample.definitionVersion)
                        val untilDeadline = held.nextDeadlineMillis?.let {
                            (it - SystemClock.elapsedRealtime()).coerceAtLeast(1L)
                        } ?: 1000L
                        delay(minOf(1000L, untilDeadline))
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                holdTracker.reset()
                value = LiveBodyThemeSample(state.selectBodyExpression(null), fresh = true, input = selectionInput)
            }
        }
    }
    // Never reuse a prior state/visit's automatic result after a pause, rule change or manual express.
    val selection = (if (foreground) live else displayed).let { previous ->
        previous.selection?.takeIf { needsBody && previous.input == selectionInput }
    } ?: state.selectBodyExpression(null)
    val selectedRef = selection.ref ?: state.active
    val originalRef = state.expression?.takeIf { state.allowMoodEffects } ?: state.active
    val resolved by produceState(ResolvedBodyTheme(originalRef, presentation.theme), state, selectedRef) {
        value = withContext(Dispatchers.IO) {
            runCatching { ResolvedBodyTheme(selectedRef, resolveChatTheme(state, selectedRef, store)) }
                .getOrElse { ResolvedBodyTheme(originalRef, presentation.theme) }
        }
    }
    SideEffect {
        if (resolved.ref == selectedRef) {
            displayed = LiveBodyThemeSample(selection, fresh = live.fresh, input = selectionInput,
                definitionVersion = live.definitionVersion)
        }
    }
    var settledThisVisit by remember { mutableStateOf(false) }
    LaunchedEffect(foreground, live.fresh, resolved.ref, selectedRef) {
        if (!foreground) settledThisVisit = false
        else if (live.fresh && resolved.ref == selectedRef) settledThisVisit = true
    }
    val transition = rememberThemeVisualTransition(resolved.ref,
        foreground && settledThisVisit && state.allowMoodEffects && ValueAnimator.areAnimatorsEnabled())
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    fun humanAction(resume: Boolean) {
        if (busy) return
        holdTracker.reset()
        busy = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (resume) store.resumeBodyFollow() else store.humanReturnToBase()
                }
                if (!resume && conversation != null) {
                    // Observation is optional and never rolls back a successful human display choice.
                    try { recordThemeReturnObservation(context, owner, conversation) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { /* The next turn must not invent an unsaved observation. */ }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                Toast.makeText(context, "显示偏好未保存，请稍后再试。", Toast.LENGTH_SHORT).show()
            } finally { busy = false }
        }
    }
    val expression = resolved.theme?.body?.expression?.takeIf { state.allowMoodEffects }
    val emotion = EmotionDisplay(enabled = state.allowMoodEffects,
        label = resolved.theme?.body?.name?.takeIf { selection.ref != null && expression != null },
        effects = expression, hasMessageExpressions = state.allowMoodEffects && presentation.messages.isNotEmpty(),
        autoPaused = selection.paused,
        autoAvailable = state.bodyFollow.enabled && selection.hasBindings,
        busy = busy, resume = { humanAction(true) }, clear = { humanAction(false) })
    CompositionLocalProvider(LocalThemeVisualTransition provides transition.takeIf { conversation != null }) {
        content(resolved.theme, emotion)
    }
    }
}

/** The human's pause only stops automatic following; later explicit AI expression remains allowed. */
@Composable internal fun BodyMoodControls(modifier: Modifier = Modifier) {
    val mood = LocalEmotionDisplay.current
    if (!mood.enabled || (mood.label == null && !mood.hasMessageExpressions && !mood.autoAvailable)) return
    Column(modifier.fillMaxWidth().testTag("body-mood-controls"),
        horizontalAlignment = Alignment.CenterHorizontally) {
        if (mood.autoPaused && mood.autoAvailable) {
            Text("自动跟随已暂停", style = MaterialTheme.typography.bodySmall)
        }
        Row(horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            if (mood.label != null || mood.hasMessageExpressions || (mood.autoAvailable && !mood.autoPaused)) {
                TextButton(onClick = mood.clear, enabled = !mood.busy,
                    modifier = Modifier.testTag("body-mood-return")) {
                    Text("回原主题")
                }
            }
            if (mood.autoAvailable && mood.autoPaused) {
                TextButton(onClick = mood.resume, enabled = !mood.busy,
                    modifier = Modifier.testTag("body-mood-resume")) {
                    Text("继续自动跟随")
                }
            }
        }
    }
}
