package com.ahm.capacitor.camera.preview;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Framework-free owner of a preview session's flash mode.
 *
 * <p>Four modes exist: {@code off}, {@code auto} and {@code on} are properties of the next still -
 * the camera fires its flash, or not, when the picture is taken - and {@code torch} is a continuous
 * light that is switched on now and stays on. The first three are set on the still use case, the
 * torch through the camera's control, which answers later and can fail. This class decides what a
 * request does, when its call is settled and with what:
 *
 * <ul>
 *   <li><b>What a lens supports.</b> All four modes when it has a flash unit, none when it has not.
 *       Anything else - {@code red-eye} among it, which the old backend reported for some cameras -
 *       is rejected with the message the plugin has always used for an unknown mode.
 *   <li><b>A mode counts once its call has resolved.</b> {@link #applied()} changes only when the
 *       change has succeeded: a torch that could not be lit leaves the still mode that was there,
 *       and a torch that could not be put out stays the recorded mode. The next photo is taken with
 *       the mode that {@link #applied()} names.
 *   <li><b>The mode is not the light.</b> The mode is what the session selected and the camera once
 *       confirmed. What is known about the light of the camera that is bound <i>now</i> is kept
 *       apart from it ({@link Light}): confirmed; being restored, while a camera that was bound
 *       again for a session whose mode is {@code torch} has been asked to light it and has not
 *       answered; or not known, after a torch request that failed, ran out of time or was cut off.
 *       No call is answered from the mode alone while the light is not confirmed: a request for
 *       the torch during a restoration waits for the camera's answer to it, and after a request
 *       whose outcome nobody knows the camera is asked again, whatever the mode says.
 *   <li><b>A restoration is not a change.</b> A torch that was confirmed and cannot be lit again on
 *       the camera that was bound for the same session is gone: the mode becomes {@code off},
 *       which is what is the case. An explicit change that never succeeded leaves the mode alone.
 *       A camera that has no flash unit to light it with - or cannot say - is not even asked: the
 *       torch is gone at the bind, and the caller is told ({@link Binding#torchLost}), because
 *       nothing else will ever say so.
 *   <li><b>One change at a time.</b> While the camera has not answered a torch request, another
 *       request is refused; so is a change while a still is being taken, whose flash is already
 *       decided.
 *   <li><b>Each accepted call settles once.</b> The camera's answer carries the token of its
 *       request. An answer for a request that was interrupted meanwhile - by a pause, a stop, a
 *       camera switch, a rebind - or that belongs to an earlier one, finds another token and does
 *       nothing: it can neither settle a newer call nor change the mode.
 *   <li><b>The mode belongs to the lens and to the session.</b> It starts {@code off}, survives a
 *       rebind of the same lens and a pause, and goes back to {@code off} when the lens changes or
 *       the lens in use has no flash unit.
 * </ul>
 *
 * <p>The class performs no camera work; the caller runs every method on the main thread.
 */
final class FlashControl {

    static final String ERROR_NOT_RECOGNISED_PREFIX = "Flash mode not recognised: ";
    static final String ERROR_CHANGE_IN_PROGRESS = "A flash mode change is already in progress";
    static final String ERROR_CAPTURE_IN_PROGRESS = "flash mode cannot be changed while a capture is in progress";
    static final String ERROR_NOT_READY = "camera preview is not ready";
    static final String ERROR_FAILED_PREFIX = "failed to set flash mode: ";

    /** The modes of the public API that Android offers. */
    enum Mode {
        OFF("off"),
        AUTO("auto"),
        ON("on"),
        TORCH("torch");

        /** The string of the JavaScript API. */
        final String value;

        Mode(String value) {
            this.value = value;
        }

        /** @return the mode with exactly that string, or null: there is no trimming and no other spelling */
        static Mode parse(String value) {
            for (Mode mode : values()) {
                if (mode.value.equals(value)) {
                    return mode;
                }
            }
            return null;
        }
    }

    /** What a request does. */
    enum Step {
        /** Reject the call with {@link Decision#message}. */
        REJECT,
        /** The mode is {@link Decision#mode} now, or was already: set it on the still use case and resolve. */
        DONE,
        /** Ask the camera to light the torch; the call stays open until {@link #onTorchAnswer}. */
        TORCH_ON,
        /** Ask the camera to put the torch out; the call stays open until {@link #onTorchAnswer}. */
        TORCH_OFF,
        /**
         * Nothing to ask: the torch is being lit again on the camera that was just bound. The call
         * stays open until {@link #onRestoreAnswer} and is settled with that restoration's outcome.
         */
        AWAIT_RESTORE
    }

    /** What is known about the light of the camera that is bound now. */
    enum Light {
        /** It is what the mode says: lit with {@code torch}, out with every other mode. */
        CONFIRMED,
        /** The mode is {@code torch} and the camera that was bound again has been asked to light it. */
        RESTORING,
        /** A torch request failed, ran out of time or was cut off: lit or not, nobody knows. */
        UNCONFIRMED
    }

    static final class Decision {

        final Step step;
        final String message;
        /** The mode that was asked for. */
        final Mode mode;
        /** With {@link Step#TORCH_ON} and {@link Step#TORCH_OFF}: the token the camera's answer has to carry. */
        final long token;
        /**
         * With {@link Step#TORCH_OFF}: the request replaces a restoration that was under way. The
         * caller drops that restoration's timer; its answer, should it still come, is stale.
         */
        final boolean abandonsRestore;

        private Decision(Step step, String message, Mode mode, long token) {
            this(step, message, mode, token, false);
        }

        private Decision(Step step, String message, Mode mode, long token, boolean abandonsRestore) {
            this.step = step;
            this.message = message;
            this.mode = mode;
            this.token = token;
            this.abandonsRestore = abandonsRestore;
        }

        @Override
        public String toString() {
            return (
                step +
                (message != null ? "(" + message + ")" : "") +
                (mode != null ? " " + mode.value : "") +
                (token > 0 ? " #" + token : "")
            );
        }
    }

    /** What the camera's answer to a torch request does. */
    enum Answer {
        /** Not the request in flight: do nothing at all. */
        IGNORED,
        /** The change succeeded: set the still use case to {@link Settlement#mode}'s still mode and resolve the call. */
        RESOLVE,
        /** The change failed: reject the call with {@link Settlement#message}. The mode is what it was. */
        REJECT
    }

    static final class Settlement {

        static final Settlement IGNORED = new Settlement(Answer.IGNORED, null, null);

        final Answer answer;
        final String message;
        /** The mode in force after this settlement. */
        final Mode mode;

        private Settlement(Answer answer, String message, Mode mode) {
            this.answer = answer;
            this.message = message;
            this.mode = mode;
        }

        @Override
        public String toString() {
            return answer + (message != null ? "(" + message + ")" : "") + (mode != null ? " " + mode.value : "");
        }
    }

    /** What {@link #onBound} tells the session to do with the camera it has just bound. */
    static final class Binding {

        /** The mode in force: set its still mode on the still use case. */
        final Mode mode;
        /**
         * Not 0 when the torch has to be lit again: ask the camera, give it a bounded time, and
         * report the outcome with {@link #onRestoreAnswer} and this token.
         */
        final long restoreToken;
        /**
         * The torch was the mode - of this lens, confirmed on the camera that was bound before -
         * and the camera that is bound now has no flash unit to light it with, or would not say
         * that it has one. There is nothing to ask and nothing to wait for: the torch is gone, the
         * mode is {@code off}, and a picture that was asked for in its light is not the picture
         * that would be taken now. Never true after {@link #onLensReleased()}: another lens starts
         * from {@code off} and has lost nothing.
         */
        final boolean torchLost;

        private Binding(Mode mode, long restoreToken, boolean torchLost) {
            this.mode = mode;
            this.restoreToken = restoreToken;
            this.torchLost = torchLost;
        }
    }

    /** What the answer to a restoration does. */
    static final class Restoration {

        static final Restoration IGNORED = new Restoration(false, false, Answer.IGNORED, null);

        /** False when the answer is not the one of the restoration under way: do nothing at all. */
        final boolean current;
        /** The torch is lit again. False: it is not, the mode is {@code off}, put out what may be lit. */
        final boolean restored;
        /** What to tell the {@code setFlashMode("torch")} call that waited for this restoration; {@link Answer#IGNORED} when none did. */
        final Answer call;
        final String message;

        private Restoration(boolean current, boolean restored, Answer call, String message) {
            this.current = current;
            this.restored = restored;
            this.call = call;
            this.message = message;
        }

        @Override
        public String toString() {
            return !current ? "IGNORED" : (restored ? "RESTORED" : "NOT RESTORED") + (call != Answer.IGNORED ? ", call " + call : "");
        }
    }

    private Mode applied = Mode.OFF;
    private Light light = Light.CONFIRMED;
    private boolean hasFlashUnit;

    /** False until a lens was bound, and again from a camera switch until the other lens is bound. */
    private boolean lensBound;
    /** The request the camera has not answered yet: its token and its target. 0 when none. */
    private long pendingToken;
    private Mode pendingTarget;
    /** The restoration the camera has not answered yet. 0 when none. */
    private long restoreToken;
    private long tokens;

    /** @return the modes of a lens, as the JavaScript API names them */
    static List<String> supportedModes(boolean hasFlashUnit) {
        if (!hasFlashUnit) {
            return Collections.emptyList();
        }
        List<String> modes = new ArrayList<>();
        for (Mode mode : Mode.values()) {
            modes.add(mode.value);
        }
        return modes;
    }

    /** @return the modes of the lens in use */
    List<String> supportedModes() {
        return supportedModes(hasFlashUnit);
    }

    /** @return the mode in force: the one the next still is taken with, or the torch */
    Mode applied() {
        return applied;
    }

    /** @return what is known about the light of the camera that is bound now */
    Light light() {
        return light;
    }

    /** @return true while a call is open: one that asked the camera for a change, or one that waits for a restoration */
    boolean isChangePending() {
        return pendingToken != 0;
    }

    /** @return true while the torch is being lit again on a camera that was bound for a session whose mode is {@code torch} */
    boolean isRestoring() {
        return light == Light.RESTORING;
    }

    /** @return true while the open call is one that waits for the restoration instead of having asked for a change */
    boolean isAwaitingRestore() {
        return pendingToken != 0 && pendingToken == restoreToken;
    }

    /** @return true when the torch may be lit: it is the mode, or nobody knows */
    boolean mayBeLit() {
        return applied == Mode.TORCH || light != Light.CONFIRMED;
    }

    boolean hasFlashUnit() {
        return hasFlashUnit;
    }

    /**
     * A generation was bound. The lens is the one of the generation before it unless
     * {@link #onLensReleased()} was called in between.
     *
     * <p>A camera that was just bound has its torch out. With every mode but {@code torch} that is
     * what the mode says, and the light is confirmed. With {@code torch} it is not: the mode stays
     * - it was confirmed once and nothing has revoked it - and a restoration begins.
     *
     * <p>A lens that says it has no flash unit has no modes, whatever was in force. When that was
     * the torch, the caller is told that it is gone ({@link Binding#torchLost}) before the mode
     * that says so is overwritten: this is the only place that still knows.
     *
     * @param flashUnit whether the lens that is bound now has a flash unit; false as well when the
     *        camera could not be asked
     * @return the mode to bring the new generation to - what was in force for a lens that stays and
     *         has a flash unit, {@code off} otherwise - whether its torch has to be lit again, and
     *         whether a torch that was the mode cannot be
     */
    Binding onBound(boolean flashUnit) {
        lensBound = true;
        hasFlashUnit = flashUnit;
        restoreToken = 0;
        boolean torchLost = false;
        if (!flashUnit) {
            torchLost = applied == Mode.TORCH;
            applied = Mode.OFF;
        }
        if (applied == Mode.TORCH) {
            light = Light.RESTORING;
            restoreToken = ++tokens;
            return new Binding(applied, restoreToken, false);
        }
        light = Light.CONFIRMED;
        return new Binding(applied, 0L, torchLost);
    }

    /**
     * The camera that was bound is given back - a pause, a stop, a rebind, a failure. A
     * restoration that was under way ends with it, unanswered: its answer, should it still come,
     * is stale. The mode stays; the next camera that is bound is brought to it.
     */
    void onBindingRetired() {
        restoreToken = 0;
        if (light == Light.RESTORING) {
            light = Light.UNCONFIRMED;
        }
    }

    /**
     * The session let go of its lens to bind the other one. Until that one is bound nobody can say
     * whether it has a flash unit, so nothing is in force and a request made in between is turned
     * away as "not ready" instead of being answered for the lens that is gone.
     */
    void onLensReleased() {
        lensBound = false;
        hasFlashUnit = false;
        applied = Mode.OFF;
        light = Light.CONFIRMED;
        restoreToken = 0;
    }

    /**
     * The camera answered the restoration with {@code token}, or the time it was given ran out.
     *
     * <p>A torch that cannot be lit again is not the mode any longer: the mode becomes {@code off}
     * - nobody asked for a change, so there is no mode "before" to keep - and the light is not
     * known until the camera has confirmed something again.
     *
     * @param failure null when the torch is lit, otherwise why not
     */
    Restoration onRestoreAnswer(long token, String failure) {
        if (token == 0 || token != restoreToken) {
            return Restoration.IGNORED;
        }
        boolean awaited = pendingToken == restoreToken;
        restoreToken = 0;
        if (awaited) {
            pendingToken = 0;
            pendingTarget = null;
        }
        if (failure != null) {
            applied = Mode.OFF;
            light = Light.UNCONFIRMED;
            return new Restoration(true, false, awaited ? Answer.REJECT : Answer.IGNORED, ERROR_FAILED_PREFIX + failure);
        }
        light = Light.CONFIRMED;
        return new Restoration(true, true, awaited ? Answer.RESOLVE : Answer.IGNORED, null);
    }

    /**
     * {@code setFlashMode(value)} on a session that has a camera.
     *
     * @param cameraBound whether a camera is bound that the mode could be set on: not while the
     *        session starts, rebinds, switches cameras or has failed
     * @param previewReady whether the preview is ready: the torch is a request to a camera that runs
     * @param captureBusy whether a still is being taken or waits for a larger stream
     */
    Decision request(String value, boolean cameraBound, boolean previewReady, boolean captureBusy) {
        Mode mode = Mode.parse(value);
        if (mode == null) {
            return new Decision(Step.REJECT, ERROR_NOT_RECOGNISED_PREFIX + value, null, 0L);
        }
        if (!cameraBound || !lensBound) {
            return new Decision(Step.REJECT, ERROR_NOT_READY, mode, 0L);
        }
        if (!hasFlashUnit) {
            return new Decision(Step.REJECT, ERROR_NOT_RECOGNISED_PREFIX + value, mode, 0L);
        }
        if (pendingToken != 0) {
            return new Decision(Step.REJECT, ERROR_CHANGE_IN_PROGRESS, mode, 0L);
        }
        if (light == Light.RESTORING) {
            if (mode == Mode.TORCH) {
                // The mode is the torch already, but the camera that was bound again has not lit
                // it yet. The call is not answered from the mode: it waits for the restoration,
                // which has its own bound, and gets that restoration's outcome.
                pendingToken = restoreToken;
                pendingTarget = Mode.TORCH;
                return new Decision(Step.AWAIT_RESTORE, null, mode, restoreToken);
            }
            if (captureBusy) {
                return new Decision(Step.REJECT, ERROR_CAPTURE_IN_PROGRESS, mode, 0L);
            }
            if (!previewReady) {
                return new Decision(Step.REJECT, ERROR_NOT_READY, mode, 0L);
            }
            // Another mode is wanted: the torch is not to be lit again after all. This request
            // takes the restoration's place and asks for the light to be put out.
            restoreToken = 0;
            light = Light.UNCONFIRMED;
            pendingToken = ++tokens;
            pendingTarget = mode;
            return new Decision(Step.TORCH_OFF, null, mode, pendingToken, true);
        }
        boolean confirmed = light == Light.CONFIRMED;
        if (confirmed && mode == applied) {
            // Nothing to change, whatever else is going on.
            return new Decision(Step.DONE, null, mode, 0L);
        }
        if (captureBusy) {
            return new Decision(Step.REJECT, ERROR_CAPTURE_IN_PROGRESS, mode, 0L);
        }
        if (confirmed && mode != Mode.TORCH && applied != Mode.TORCH) {
            // From one still mode to another: nothing to ask the camera for.
            applied = mode;
            return new Decision(Step.DONE, null, mode, 0L);
        }
        // From here on the camera is asked: for a change to or from the torch, and - while nobody
        // knows whether the torch is lit - for any mode at all, the one in force included. A
        // request that timed out may have been carried out later; the mode that was recorded
        // before it says nothing about the light then.
        if (!previewReady) {
            return new Decision(Step.REJECT, ERROR_NOT_READY, mode, 0L);
        }
        pendingToken = ++tokens;
        pendingTarget = mode;
        return new Decision(mode == Mode.TORCH ? Step.TORCH_ON : Step.TORCH_OFF, null, mode, pendingToken);
    }

    /**
     * The camera answered the torch request with {@code token}.
     *
     * @param failure null when the torch is in the state that was asked for, otherwise why not
     */
    Settlement onTorchAnswer(long token, String failure) {
        if (token == 0 || token != pendingToken || token == restoreToken) {
            // Not the request in flight - or the open call is one that waits for a restoration,
            // which is answered by onRestoreAnswer and by nothing else.
            return Settlement.IGNORED;
        }
        Mode target = pendingTarget;
        pendingToken = 0;
        pendingTarget = null;
        if (failure != null) {
            // The mode is what it was. The light is not known: a request the camera did not
            // confirm may still have been carried out, or be carried out later.
            light = Light.UNCONFIRMED;
            return new Settlement(Answer.REJECT, ERROR_FAILED_PREFIX + failure, applied);
        }
        applied = target;
        light = Light.CONFIRMED;
        return new Settlement(Answer.RESOLVE, null, applied);
    }

    /**
     * Whatever ends the open call before it was answered: a pause, a stop, a camera switch, a
     * rebind, a failed session. The caller rejects the call; a late answer is ignored. A call that
     * waited for a restoration leaves the restoration to {@link #onBindingRetired()}.
     *
     * @return true when a call was open
     */
    boolean interrupt() {
        if (pendingToken == 0) {
            return false;
        }
        if (pendingToken != restoreToken) {
            // A request to the camera was cut off: carried out or not, nobody knows.
            light = Light.UNCONFIRMED;
        }
        pendingToken = 0;
        pendingTarget = null;
        return true;
    }

    @Override
    public String toString() {
        return (
            "FlashControl{applied=" +
            applied.value +
            ", light=" +
            light +
            ", flashUnit=" +
            hasFlashUnit +
            (restoreToken != 0 ? ", restoring #" + restoreToken : "") +
            (pendingToken != 0 ? ", pending " + pendingTarget.value + " #" + pendingToken : "") +
            "}"
        );
    }
}
