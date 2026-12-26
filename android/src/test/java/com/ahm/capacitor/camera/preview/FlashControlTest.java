package com.ahm.capacitor.camera.preview;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.ahm.capacitor.camera.preview.FlashControl.Answer;
import com.ahm.capacitor.camera.preview.FlashControl.Binding;
import com.ahm.capacitor.camera.preview.FlashControl.Decision;
import com.ahm.capacitor.camera.preview.FlashControl.Light;
import com.ahm.capacitor.camera.preview.FlashControl.Mode;
import com.ahm.capacitor.camera.preview.FlashControl.Restoration;
import com.ahm.capacitor.camera.preview.FlashControl.Settlement;
import com.ahm.capacitor.camera.preview.FlashControl.Step;
import java.util.Arrays;
import java.util.Collections;
import org.junit.Test;

/** The flash mode of a session: what a lens supports, what a request does, and which answer settles which call. */
public class FlashControlTest {

    private static FlashControl withFlashUnit() {
        FlashControl control = new FlashControl();
        control.onBound(true);
        return control;
    }

    @Test
    public void aLensWithAFlashUnitHasTheFourModesAndOneWithoutHasNone() {
        assertEquals(Arrays.asList("off", "auto", "on", "torch"), FlashControl.supportedModes(true));
        assertEquals(Collections.emptyList(), FlashControl.supportedModes(false));
        FlashControl control = new FlashControl();
        assertEquals("nothing is known before a camera is bound", Collections.emptyList(), control.supportedModes());
        control.onBound(true);
        assertEquals(Arrays.asList("off", "auto", "on", "torch"), control.supportedModes());
        control.onLensReleased();
        control.onBound(false);
        assertEquals(Collections.emptyList(), control.supportedModes());
    }

    @Test
    public void onlyTheFourStringsOfTheApiAreModes() {
        assertEquals(Mode.TORCH, Mode.parse("torch"));
        for (String other : new String[] { "red-eye", "strobe", "Torch", " on", "ON", "", "flash", null }) {
            assertNull(String.valueOf(other), Mode.parse(other));
        }
        FlashControl control = withFlashUnit();
        for (String other : new String[] { "red-eye", "strobe", "Torch", "ON" }) {
            Decision decision = control.request(other, true, true, false);
            assertEquals(Step.REJECT, decision.step);
            assertEquals("Flash mode not recognised: " + other, decision.message);
        }
        assertEquals(Mode.OFF, control.applied());
        assertFalse(control.isChangePending());
    }

    @Test
    public void aSessionStartsWithTheFlashOffAndAStillModeIsInForceAtOnce() {
        FlashControl control = withFlashUnit();
        assertEquals(Mode.OFF, control.applied());

        Decision on = control.request("on", true, true, false);
        assertEquals(Step.DONE, on.step);
        assertEquals(Mode.ON, control.applied());
        assertEquals(Step.DONE, control.request("auto", true, true, false).step);
        assertEquals(Mode.AUTO, control.applied());
        assertEquals("the same mode again changes nothing and resolves", Step.DONE, control.request("auto", true, true, false).step);
        assertEquals(Step.DONE, control.request("off", true, true, false).step);
        assertEquals(Mode.OFF, control.applied());
        assertFalse(control.isChangePending());
    }

    @Test
    public void aLensWithoutAFlashUnitRejectsEveryModeIncludingOff() {
        FlashControl control = new FlashControl();
        control.onBound(false);
        for (String mode : new String[] { "off", "auto", "on", "torch", "red-eye" }) {
            Decision decision = control.request(mode, true, true, false);
            assertEquals(mode, Step.REJECT, decision.step);
            assertEquals("Flash mode not recognised: " + mode, decision.message);
        }
        assertEquals(Mode.OFF, control.applied());
    }

    @Test
    public void theTorchIsInForceOnlyOnceTheCameraHasLitIt() {
        FlashControl control = withFlashUnit();
        control.request("on", true, true, false);

        Decision torch = control.request("torch", true, true, false);
        assertEquals(Step.TORCH_ON, torch.step);
        assertTrue(torch.token > 0);
        assertEquals("not yet: the next photo still has the flash on", Mode.ON, control.applied());
        assertTrue(control.isChangePending());

        Settlement lit = control.onTorchAnswer(torch.token, null);
        assertEquals(Answer.RESOLVE, lit.answer);
        assertEquals(Mode.TORCH, lit.mode);
        assertEquals(Mode.TORCH, control.applied());
        assertFalse(control.isChangePending());
        assertEquals("an answer settles once", Answer.IGNORED, control.onTorchAnswer(torch.token, null).answer);
    }

    @Test
    public void aTorchThatCannotBeLitRejectsAndLeavesTheModeThatWasThere() {
        FlashControl control = withFlashUnit();
        control.request("auto", true, true, false);
        Decision torch = control.request("torch", true, true, false);

        Settlement failed = control.onTorchAnswer(torch.token, "the camera is not active");
        assertEquals(Answer.REJECT, failed.answer);
        assertEquals("failed to set flash mode: the camera is not active", failed.message);
        assertEquals(Mode.AUTO, failed.mode);
        assertEquals(Mode.AUTO, control.applied());
        assertFalse(control.isChangePending());
        assertEquals("what the camera did with the request it did not confirm, nobody knows", Light.UNCONFIRMED, control.light());
        assertEquals("and another request is accepted", Step.TORCH_ON, control.request("torch", true, true, false).step);
    }

    @Test
    public void leavingTheTorchForAStillModeWaitsForTheTorchToBeOutAndATorchThatStaysLitStaysTheMode() {
        FlashControl control = withFlashUnit();
        control.onTorchAnswer(control.request("torch", true, true, false).token, null);
        assertEquals(Mode.TORCH, control.applied());

        Decision on = control.request("on", true, true, false);
        assertEquals(Step.TORCH_OFF, on.step);
        assertEquals("the still mode is not set while the torch may still be lit", Mode.TORCH, control.applied());
        Settlement out = control.onTorchAnswer(on.token, null);
        assertEquals(Answer.RESOLVE, out.answer);
        assertEquals(Mode.ON, control.applied());

        control.onTorchAnswer(control.request("torch", true, true, false).token, null);
        Decision off = control.request("off", true, true, false);
        assertEquals(Step.TORCH_OFF, off.step);
        Settlement stuck = control.onTorchAnswer(off.token, "refused");
        assertEquals(Answer.REJECT, stuck.answer);
        assertEquals("no false success: the mode is still what the light is", Mode.TORCH, control.applied());
    }

    @Test
    public void whileTheCameraHasNotAnsweredAnotherRequestIsRefusedAndTheFirstStillSettles() {
        FlashControl control = withFlashUnit();
        Decision first = control.request("torch", true, true, false);

        for (String second : new String[] { "off", "on", "auto", "torch" }) {
            Decision refused = control.request(second, true, true, false);
            assertEquals(second, Step.REJECT, refused.step);
            assertEquals("A flash mode change is already in progress", refused.message);
        }
        assertEquals(
            "an unknown mode is still an unknown mode",
            "Flash mode not recognised: strobe",
            control.request("strobe", true, true, false).message
        );
        assertEquals(Answer.RESOLVE, control.onTorchAnswer(first.token, null).answer);
        assertEquals(Mode.TORCH, control.applied());
        assertEquals(Step.TORCH_OFF, control.request("off", true, true, false).step);
    }

    @Test
    public void aChangeWhileAStillIsBeingTakenIsRefusedAndTheSameModeIsNotAChange() {
        FlashControl control = withFlashUnit();
        control.request("on", true, true, false);

        Decision during = control.request("off", true, true, true);
        assertEquals(Step.REJECT, during.step);
        assertEquals("flash mode cannot be changed while a capture is in progress", during.message);
        assertEquals("the still in flight keeps its flash", Mode.ON, control.applied());
        assertEquals(Step.REJECT, control.request("torch", true, true, true).step);
        assertEquals("asking for what is in force resolves", Step.DONE, control.request("on", true, true, true).step);
        assertEquals(Step.DONE, control.request("off", true, true, false).step);
    }

    @Test
    public void theTorchNeedsARunningPreviewAndAStillModeDoesNot() {
        FlashControl control = withFlashUnit();
        Decision torch = control.request("torch", true, false, false);
        assertEquals(Step.REJECT, torch.step);
        assertEquals("camera preview is not ready", torch.message);
        assertFalse(control.isChangePending());
        assertEquals(
            "a still mode is set on a camera that is bound, whether it shows frames yet or not",
            Step.DONE,
            control.request("on", true, false, false).step
        );
        assertEquals(Mode.ON, control.applied());
    }

    @Test
    public void anAnswerForARequestThatWasInterruptedOrThatIsNotTheOneInFlightDoesNothing() {
        FlashControl control = withFlashUnit();
        assertFalse("nothing in flight", control.interrupt());

        Decision first = control.request("torch", true, true, false);
        assertTrue(control.interrupt());
        assertFalse(control.isChangePending());
        assertEquals(Mode.OFF, control.applied());
        assertEquals("the late answer lights nothing", Answer.IGNORED, control.onTorchAnswer(first.token, null).answer);
        assertEquals(Mode.OFF, control.applied());

        // A newer request: the stale answer of the first must not settle it, in either direction.
        Decision second = control.request("torch", true, true, false);
        assertTrue(second.token != first.token);
        assertEquals(Answer.IGNORED, control.onTorchAnswer(first.token, null).answer);
        assertEquals(Answer.IGNORED, control.onTorchAnswer(first.token, "failed long ago").answer);
        assertTrue(control.isChangePending());
        assertEquals(Answer.RESOLVE, control.onTorchAnswer(second.token, null).answer);
        assertEquals(Mode.TORCH, control.applied());
        assertEquals("a token that never existed", Answer.IGNORED, control.onTorchAnswer(0L, null).answer);
        assertEquals(Answer.IGNORED, control.onTorchAnswer(999L, null).answer);
    }

    @Test
    public void theModeSurvivesARebindOfTheSameLensAndEndsWithTheLens() {
        FlashControl control = withFlashUnit();
        control.onTorchAnswer(control.request("torch", true, true, false).token, null);

        control.onBindingRetired();
        assertEquals("a turn, a replaced surface, a larger still stream, a resume", Mode.TORCH, control.onBound(true).mode);
        assertEquals(Mode.TORCH, control.applied());
        control.onLensReleased();
        Binding other = control.onBound(true);
        assertEquals("the other lens starts with the flash off", Mode.OFF, other.mode);
        assertEquals("and with nothing to light again", 0L, other.restoreToken);
        assertEquals(Mode.OFF, control.applied());
        assertEquals(Light.CONFIRMED, control.light());

        control.request("on", true, true, false);
        control.onLensReleased();
        Binding none = control.onBound(false);
        assertEquals("a lens without a flash unit has no mode", Mode.OFF, none.mode);
        assertEquals(0L, none.restoreToken);
        assertEquals(Collections.emptyList(), control.supportedModes());
        control.onLensReleased();
        assertEquals("and back on the first lens nothing comes back by itself", Mode.OFF, control.onBound(true).mode);
    }

    @Test
    public void aStillModeIsConfirmedOnEveryCameraThatIsBoundAndNeedsNoRestoration() {
        FlashControl control = withFlashUnit();
        control.request("auto", true, true, false);
        // A torch request that was cut off leaves the light unknown on that camera ...
        control.request("torch", true, true, false);
        assertTrue(control.interrupt());
        assertEquals(Light.UNCONFIRMED, control.light());
        assertTrue("nobody knows", control.mayBeLit());
        // ... and the camera that is bound next starts with its torch out, which is what auto says.
        control.onBindingRetired();
        Binding next = control.onBound(true);
        assertEquals(Mode.AUTO, next.mode);
        assertEquals(0L, next.restoreToken);
        assertEquals(Light.CONFIRMED, control.light());
        assertFalse(control.mayBeLit());
        assertEquals(Step.DONE, control.request("auto", true, true, false).step);
    }

    @Test
    public void aTorchTheSameLensCannotLightAnyMoreIsReportedAsLostBeforeTheModeThatSaidSoIsGone() {
        // The camera that is bound again - a turn, a resume, a larger still stream - says it has
        // no flash unit, or could not be asked, which the session reports the same way.
        FlashControl control = withTheTorchLit();
        control.onBindingRetired();
        Binding gone = control.onBound(false);
        assertTrue("the torch was the mode and cannot be lit again", gone.torchLost);
        assertEquals("nothing is asked of a camera without a flash unit", 0L, gone.restoreToken);
        assertEquals(Mode.OFF, gone.mode);
        assertEquals(Mode.OFF, control.applied());
        assertEquals("a camera that was just bound has its torch out", Light.CONFIRMED, control.light());
        assertFalse(control.isRestoring());
        assertFalse(control.mayBeLit());
        assertEquals(Collections.emptyList(), control.supportedModes());

        // It is lost once: the next camera that is bound has nothing left to lose ...
        control.onBindingRetired();
        Binding still = control.onBound(false);
        assertFalse(still.torchLost);
        // ... and one that has a flash unit again starts from off, and the torch can be chosen again.
        control.onBindingRetired();
        Binding back = control.onBound(true);
        assertFalse(back.torchLost);
        assertEquals("nothing comes back by itself", Mode.OFF, back.mode);
        assertEquals(0L, back.restoreToken);
        assertEquals(Answer.RESOLVE, control.onTorchAnswer(control.request("torch", true, true, false).token, null).answer);
        assertEquals(Mode.TORCH, control.applied());
    }

    @Test
    public void aTorchThatWasStillBeingLitAgainIsLostTheSameWayWhenTheNextCameraHasNoFlashUnit() {
        FlashControl control = withTheTorchLit();
        rebound(control);
        // That restoration was never answered: its camera was given back, and the next one says no.
        control.onBindingRetired();
        assertEquals(Mode.TORCH, control.applied());
        Binding gone = control.onBound(false);
        assertTrue(gone.torchLost);
        assertEquals(0L, gone.restoreToken);
        assertEquals(Mode.OFF, control.applied());
    }

    @Test
    public void onlyATorchOfTheSameLensIsLostNotAStillModeAndNotTheOffOfACameraSwitchOrOfALensThatNeverHadAFlashUnit() {
        // A lens that never had a flash unit never had a mode.
        FlashControl never = new FlashControl();
        assertFalse(never.onBound(false).torchLost);
        never.onBindingRetired();
        assertFalse(never.onBound(false).torchLost);

        // A camera switch ends the mode on purpose, before the other lens is bound.
        FlashControl switched = withTheTorchLit();
        switched.onBindingRetired();
        switched.onLensReleased();
        Binding other = switched.onBound(false);
        assertFalse("the other lens starts from off and has lost nothing", other.torchLost);
        assertEquals(Mode.OFF, other.mode);

        // A still mode is a setting of the next picture, not a light that was on.
        FlashControl still = withFlashUnit();
        assertEquals(Step.DONE, still.request("on", true, true, false).step);
        still.onBindingRetired();
        Binding none = still.onBound(false);
        assertFalse(none.torchLost);
        assertEquals(Mode.OFF, none.mode);

        // And a torch that is lit again on a camera that has a flash unit is a restoration, not a loss.
        FlashControl kept = withTheTorchLit();
        assertFalse(rebound(kept).torchLost);

        // A torch that was asked for and never confirmed was never the mode.
        FlashControl asked = withFlashUnit();
        asked.request("torch", true, true, false);
        assertTrue(asked.interrupt());
        asked.onBindingRetired();
        assertFalse(asked.onBound(false).torchLost);
    }

    private static FlashControl withTheTorchLit() {
        FlashControl control = withFlashUnit();
        assertEquals(Answer.RESOLVE, control.onTorchAnswer(control.request("torch", true, true, false).token, null).answer);
        assertEquals(Light.CONFIRMED, control.light());
        return control;
    }

    /** The torch is lit, and the camera is bound again: a turn, a resume, a larger still stream. */
    private static Binding rebound(FlashControl control) {
        control.onBindingRetired();
        Binding binding = control.onBound(true);
        assertEquals(Mode.TORCH, binding.mode);
        assertTrue("the torch has to be lit again", binding.restoreToken != 0L);
        assertEquals(Light.RESTORING, control.light());
        assertTrue(control.isRestoring());
        return binding;
    }

    @Test
    public void afterARebindTheTorchIsTheModeButATorchCallIsNotAnsweredBeforeTheCameraHasLitItAgain() {
        FlashControl control = withTheTorchLit();
        Binding binding = rebound(control);
        assertFalse("a restoration is nobody's call", control.isChangePending());

        Decision again = control.request("torch", true, false, false);
        assertEquals("not DONE: the mode says torch, the camera has not", Step.AWAIT_RESTORE, again.step);
        assertEquals("answered by the restoration", binding.restoreToken, again.token);
        assertTrue(control.isChangePending());
        assertTrue(control.isAwaitingRestore());
        for (String second : new String[] { "torch", "off", "on", "auto" }) {
            Decision refused = control.request(second, true, true, false);
            assertEquals(second, Step.REJECT, refused.step);
            assertEquals(second, "A flash mode change is already in progress", refused.message);
        }
        assertEquals(
            "the answer to a torch request is not the answer to a restoration",
            Answer.IGNORED,
            control.onTorchAnswer(again.token, null).answer
        );
        assertTrue(control.isChangePending());

        Restoration lit = control.onRestoreAnswer(binding.restoreToken, null);
        assertTrue(lit.current);
        assertTrue(lit.restored);
        assertEquals("the waiting call resolves with it", Answer.RESOLVE, lit.call);
        assertEquals(Mode.TORCH, control.applied());
        assertEquals(Light.CONFIRMED, control.light());
        assertFalse(control.isChangePending());
        assertFalse(control.isRestoring());
        assertFalse("a restoration is answered once", control.onRestoreAnswer(binding.restoreToken, null).current);
        assertEquals("and now the torch is what the camera says too", Step.DONE, control.request("torch", true, true, false).step);
    }

    @Test
    public void aTorchCallDuringARestorationWaitsEvenWhileACaptureWaitsBecauseItAsksTheCameraForNothing() {
        FlashControl control = withTheTorchLit();
        rebound(control);
        assertEquals(Step.AWAIT_RESTORE, control.request("torch", true, true, true).step);
    }

    @Test
    public void aRestorationNobodyWaitsForSettlesNoCall() {
        FlashControl control = withTheTorchLit();
        Binding binding = rebound(control);
        Restoration lit = control.onRestoreAnswer(binding.restoreToken, null);
        assertTrue(lit.current && lit.restored);
        assertEquals(Answer.IGNORED, lit.call);
        assertEquals(Light.CONFIRMED, control.light());

        Binding second = rebound(control);
        Restoration failed = control.onRestoreAnswer(second.restoreToken, "no torch today");
        assertTrue(failed.current);
        assertFalse(failed.restored);
        assertEquals(Answer.IGNORED, failed.call);
    }

    @Test
    public void aTorchThatCouldNotBeLitAgainAfterARebindIsNotTheModeAnyMoreAndNothingIsAnsweredFromTheModeUntilTheCameraHasConfirmedSomething() {
        FlashControl control = withTheTorchLit();
        Binding binding = rebound(control);
        Decision waiting = control.request("torch", true, true, false);
        assertEquals(Step.AWAIT_RESTORE, waiting.step);

        Restoration failed = control.onRestoreAnswer(binding.restoreToken, "the camera did not answer within 5000ms");
        assertTrue(failed.current);
        assertFalse(failed.restored);
        assertEquals("the call that waited is told", Answer.REJECT, failed.call);
        assertEquals("failed to set flash mode: the camera did not answer within 5000ms", failed.message);
        assertEquals("nobody asked for a change, so there is no mode before it to keep", Mode.OFF, control.applied());
        assertEquals(Light.UNCONFIRMED, control.light());
        assertTrue("the request may be carried out yet", control.mayBeLit());
        assertFalse(control.isChangePending());
        assertFalse("the late answer lights nothing and confirms nothing", control.onRestoreAnswer(binding.restoreToken, null).current);
        assertEquals(Mode.OFF, control.applied());
        assertEquals(Light.UNCONFIRMED, control.light());

        // Recovery, either way. Neither is answered from the mode: off is the mode, and still the camera is asked.
        Decision off = control.request("off", true, true, false);
        assertEquals("off asks the camera to put out what may have been lit late", Step.TORCH_OFF, off.step);
        assertFalse(off.abandonsRestore);
        assertEquals(Answer.RESOLVE, control.onTorchAnswer(off.token, null).answer);
        assertEquals(Light.CONFIRMED, control.light());
        assertFalse(control.mayBeLit());
        assertEquals("and now off is off", Step.DONE, control.request("off", true, true, false).step);

        Decision retry = control.request("torch", true, true, false);
        assertEquals(Step.TORCH_ON, retry.step);
        assertEquals(Answer.RESOLVE, control.onTorchAnswer(retry.token, null).answer);
        assertEquals(Mode.TORCH, control.applied());
    }

    @Test
    public void anotherModeDuringARestorationTakesItsPlaceAndTheRestorationsOwnAnswerIsStale() {
        FlashControl control = withTheTorchLit();
        Binding binding = rebound(control);

        Decision early = control.request("off", true, false, false);
        assertEquals("the camera shows no frame yet: it cannot be asked", Step.REJECT, early.step);
        assertEquals("camera preview is not ready", early.message);
        Decision busy = control.request("off", true, true, true);
        assertEquals(Step.REJECT, busy.step);
        assertEquals("flash mode cannot be changed while a capture is in progress", busy.message);
        assertTrue("both left the restoration alone", control.isRestoring());

        Decision off = control.request("off", true, true, false);
        assertEquals(Step.TORCH_OFF, off.step);
        assertTrue("the caller drops the restoration's timer", off.abandonsRestore);
        assertTrue(off.token != binding.restoreToken);
        assertFalse(control.isRestoring());
        assertFalse(control.isAwaitingRestore());
        assertEquals("the mode is the torch until the camera has put it out", Mode.TORCH, control.applied());

        assertFalse("the restoration's answer acts on nothing", control.onRestoreAnswer(binding.restoreToken, null).current);
        assertFalse(control.onRestoreAnswer(binding.restoreToken, "replaced by a newer request").current);
        assertTrue(control.isChangePending());
        assertEquals(Mode.TORCH, control.applied());

        assertEquals(Answer.RESOLVE, control.onTorchAnswer(off.token, null).answer);
        assertEquals(Mode.OFF, control.applied());
        assertEquals(Light.CONFIRMED, control.light());
    }

    @Test
    public void aModeThatTookARestorationsPlaceAndFailedLeavesTheTorchTheModeButNotConfirmed() {
        FlashControl control = withTheTorchLit();
        rebound(control);
        Decision on = control.request("on", true, true, false);
        assertEquals(Step.TORCH_OFF, on.step);

        assertEquals(Answer.REJECT, control.onTorchAnswer(on.token, "refused").answer);
        assertEquals("an explicit change that failed leaves the mode", Mode.TORCH, control.applied());
        assertEquals(Light.UNCONFIRMED, control.light());
        assertEquals(
            "the torch is the mode and still the camera is asked",
            Step.TORCH_ON,
            control.request("torch", true, true, false).step
        );
    }

    @Test
    public void afterAnOffThatRanOutOfTimeTheTorchThatIsStillTheModeConfirmsNothing() {
        FlashControl control = withTheTorchLit();
        Decision off = control.request("off", true, true, false);
        assertEquals(Step.TORCH_OFF, off.step);

        Settlement timedOut = control.onTorchAnswer(off.token, "the camera did not confirm the change within 5000ms");
        assertEquals(Answer.REJECT, timedOut.answer);
        assertEquals("the mode is what it was", Mode.TORCH, control.applied());
        assertEquals(Light.UNCONFIRMED, control.light());
        // The camera carries the request out after all. Nobody is told; the light is out.
        assertEquals(Answer.IGNORED, control.onTorchAnswer(off.token, null).answer);
        assertEquals(Mode.TORCH, control.applied());

        Decision torch = control.request("torch", true, true, false);
        assertEquals("not DONE from the recorded mode: the camera is asked", Step.TORCH_ON, torch.step);
        Decision refused = control.request("torch", true, true, false);
        assertEquals("A flash mode change is already in progress", refused.message);
        assertEquals(Answer.RESOLVE, control.onTorchAnswer(torch.token, null).answer);
        assertEquals(Light.CONFIRMED, control.light());
        assertEquals("confirmed now, and only now answered from the mode", Step.DONE, control.request("torch", true, true, false).step);

        // The other recovery: off again.
        Decision second = control.request("off", true, true, false);
        assertEquals(Answer.REJECT, control.onTorchAnswer(second.token, "timed out").answer);
        Decision third = control.request("off", true, true, false);
        assertEquals(Step.TORCH_OFF, third.step);
        assertEquals(Answer.RESOLVE, control.onTorchAnswer(third.token, null).answer);
        assertEquals(Mode.OFF, control.applied());
        assertEquals(Light.CONFIRMED, control.light());
    }

    @Test
    public void afterATorchRequestWhoseOutcomeNobodyKnowsEvenAStillModeAsksTheCameraToPutTheLightOutFirst() {
        FlashControl control = withFlashUnit();
        control.request("auto", true, true, false);
        Decision torch = control.request("torch", true, true, false);
        assertEquals(Answer.REJECT, control.onTorchAnswer(torch.token, "timed out").answer);
        assertEquals(Mode.AUTO, control.applied());
        assertEquals(Light.UNCONFIRMED, control.light());

        Decision same = control.request("auto", true, true, false);
        assertEquals("the mode in force, and still not answered from the record", Step.TORCH_OFF, same.step);
        assertEquals(Answer.REJECT, control.onTorchAnswer(same.token, "refused").answer);
        assertEquals(Mode.AUTO, control.applied());

        assertEquals(
            "a capture in flight keeps what it has",
            "flash mode cannot be changed while a capture is in progress",
            control.request("auto", true, true, true).message
        );
        assertEquals(
            "and the camera has to run to be asked",
            "camera preview is not ready",
            control.request("on", true, false, false).message
        );

        Decision on = control.request("on", true, true, false);
        assertEquals(Step.TORCH_OFF, on.step);
        assertEquals(Mode.AUTO, control.applied());
        assertEquals(Answer.RESOLVE, control.onTorchAnswer(on.token, null).answer);
        assertEquals(Mode.ON, control.applied());
        assertEquals(Light.CONFIRMED, control.light());
        assertEquals("from here a still mode is a still mode again", Step.DONE, control.request("auto", true, false, false).step);
    }

    @Test
    public void aRestorationBelongsToItsBindingAndTheNextBindingBeginsItsOwn() {
        FlashControl control = withTheTorchLit();
        Binding first = rebound(control);
        Decision waiting = control.request("torch", true, true, false);
        assertEquals(Step.AWAIT_RESTORE, waiting.step);

        // A pause, a turn, a stop: the caller ends the call, then the binding.
        assertTrue(control.interrupt());
        assertEquals("the call is gone, the restoration is the binding's", Light.RESTORING, control.light());
        control.onBindingRetired();
        assertEquals(Light.UNCONFIRMED, control.light());
        assertFalse(control.isRestoring());
        assertEquals("the mode stays: the next camera is brought to it", Mode.TORCH, control.applied());
        assertFalse(control.onRestoreAnswer(first.restoreToken, null).current);
        assertFalse(control.onRestoreAnswer(first.restoreToken, "cancelled").current);
        assertEquals(Mode.TORCH, control.applied());

        Binding second = control.onBound(true);
        assertTrue(second.restoreToken != 0L && second.restoreToken != first.restoreToken);
        assertFalse(
            "the answer of the binding before acts on nothing of this one",
            control.onRestoreAnswer(first.restoreToken, "cancelled").current
        );
        assertEquals(Mode.TORCH, control.applied());
        assertTrue(control.isRestoring());
        Restoration lit = control.onRestoreAnswer(second.restoreToken, null);
        assertTrue(lit.current && lit.restored);
        assertEquals("nobody waited on this binding", Answer.IGNORED, lit.call);
        assertEquals(Light.CONFIRMED, control.light());
    }

    @Test
    public void aCallThatWaitedForARestorationAndWasCutOffLeavesTheRestorationToRun() {
        FlashControl control = withTheTorchLit();
        Binding binding = rebound(control);
        control.request("torch", true, true, false);
        assertTrue(control.interrupt());
        assertFalse(control.isChangePending());
        assertTrue(control.isRestoring());

        Restoration lit = control.onRestoreAnswer(binding.restoreToken, null);
        assertTrue(lit.current && lit.restored);
        assertEquals("its call was told already", Answer.IGNORED, lit.call);
    }

    @Test
    public void aCameraSwitchEndsARestorationAndATokenOfOneKindIsNeverTheOtherKind() {
        FlashControl control = withTheTorchLit();
        Binding binding = rebound(control);
        control.onLensReleased();
        assertFalse(control.isRestoring());
        assertFalse(control.onRestoreAnswer(binding.restoreToken, null).current);
        assertEquals(Mode.OFF, control.applied());

        control.onBound(true);
        Decision torch = control.request("torch", true, true, false);
        assertFalse("a request's token answers no restoration", control.onRestoreAnswer(torch.token, null).current);
        assertFalse(control.onRestoreAnswer(0L, null).current);
        assertTrue(control.isChangePending());
        assertEquals(Answer.RESOLVE, control.onTorchAnswer(torch.token, null).answer);
    }

    @Test
    public void betweenTwoLensesNothingIsInForceAndARequestIsNotAnsweredForTheLensThatIsGone() {
        FlashControl control = withFlashUnit();
        control.request("on", true, true, false);

        control.onLensReleased();

        assertEquals("nothing is in force for a lens nobody knows yet", Mode.OFF, control.applied());
        assertEquals(Collections.emptyList(), control.supportedModes());
        Decision during = control.request("on", true, true, false);
        assertEquals(Step.REJECT, during.step);
        assertEquals("camera preview is not ready", during.message);
        assertEquals(
            "an unknown mode is an unknown mode at any time",
            "Flash mode not recognised: strobe",
            control.request("strobe", true, true, false).message
        );

        assertEquals(Mode.OFF, control.onBound(true).mode);
        assertEquals("and the lens that was bound answers for itself", Step.DONE, control.request("on", true, true, false).step);
    }

    @Test
    public void whileNoCameraIsBoundNothingChangesWhateverTheLensWas() {
        FlashControl control = withFlashUnit();
        for (String mode : new String[] { "auto", "on", "torch", "off" }) {
            Decision decision = control.request(mode, false, false, false);
            assertEquals(mode, Step.REJECT, decision.step);
            assertEquals(mode, "camera preview is not ready", decision.message);
        }
        assertEquals(Mode.OFF, control.applied());
        assertFalse(control.isChangePending());
        assertEquals("Flash mode not recognised: strobe", control.request("strobe", false, false, false).message);
    }

    @Test
    public void beforeAnyLensWasBoundARequestIsNotReady() {
        FlashControl control = new FlashControl();
        assertEquals("camera preview is not ready", control.request("auto", true, true, false).message);
        assertEquals("Flash mode not recognised: red-eye", control.request("red-eye", true, true, false).message);
    }
}
