package com.nuvio.app.core.identity

/*
 * W4 (docs/batch-scope-identity-spec.md, 10.3, "Lifecycle"; r4-14): the life of one piece of
 * stamped work, cut to the core's three shapes, as a pure transition function. Every reachable
 * state has a cancellation or terminal outcome, and a result applies only in a section whose
 * verdict was taken on the work's stamp. The callers (C2) carry out the effects; this type owns no
 * state and takes no lock.
 *
 * Cancellation is not a gate input: a cancel is an event like any other here, and the gate's own
 * decision is the verdict a section event carries.
 */
object BoundWorkLifecycle {

    /** F: fetch then apply (a pull). S: export, send, result (a push; the seed is S with a staging peek). L: a local write. */
    enum class Shape { Fetch, Send, Local }

    enum class Outcome { NotOpen, Committed, Refused, Cancelled, Failed, Applied, NotSent, Unknown, ResultRefused }

    /** What changed identity under a live work (it changes no state; the next section refuses). */
    enum class IdentityChange { OtherSlot, SameSlotOtherAccount }

    sealed interface State {
        data object Start : State
        data object Stamped : State
        data object Fetching : State
        data object Fetched : State
        /** S: the payload was read in a section under the stamp. */
        data object Exported : State
        /** S: the session captured for the stamp ([session] identifies it). */
        data class Bound(val session: Long) : State
        data object InFlight : State
        /** S: the response arrived; [success] = the RPC succeeded (Rejected = a definite failure). */
        data class Completed(val success: Boolean) : State
        data class Done(val outcome: Outcome) : State
    }

    sealed interface Event {
        /** The stamp was taken: [open] false when `IdentityGate.stamp()` was null. */
        data class Stamp(val open: Boolean) : Event
        data object Fetch : Event
        data object Ok : Event
        data object Error : Event
        /**
         * A section under the stamp; [commits] is the gate's verdict. [migratedWithoutSeed]: an F
         * apply section that established every staged value already has its remote row (10.4).
         */
        data class Section(val commits: Boolean, val migratedWithoutSeed: Boolean = false) : Event
        /** S: the capture for the stamp; [session] null = refused (no session, gate refused). */
        data class Capture(val session: Long?) : Event
        /** The live session was replaced (the captured one is still what is sent). */
        data object CredentialReplaced : Event
        /** S: the request goes out; [liveSession] is the session live at that moment (never used). */
        data class Dispatch(val liveSession: Long?) : Event
        data object Success : Event
        data object Rejected : Event
        /** Timeout or transport failure: nothing applied, a staged value is kept. */
        data object Unknown : Event
        /** S: the result section under the stamp; [commits] is the gate's verdict. */
        data class ResultSection(val commits: Boolean) : Event
        data object Cancel : Event
        data class IdentityChanged(val change: IdentityChange) : Event
    }

    sealed interface Effect {
        /** A section applied (a pull's apply, a local write, a send's result bookkeeping). */
        data object Applied : Effect
        /** The request was sent with [session]. */
        data class Sent(val session: Long) : Effect
        /** The staged value's peeked revision was removed (10.4 path iii). */
        data object StagingRemoved : Effect
    }

    /** [state] after the event and what the caller does. An event that does not apply leaves the state as it was. */
    data class Step(val state: State, val effects: List<Effect> = emptyList())

    /**
     * The one transition function (10.3's table). [staged]: an S work carrying a staged value (the
     * seed), or an F work whose apply may establish the migration without a seed.
     */
    fun step(shape: Shape, staged: Boolean, state: State, event: Event): Step {
        val same = Step(state)
        return when (state) {
            is State.Done -> same
            State.Start -> when (event) {
                is Event.Stamp -> Step(if (event.open) State.Stamped else State.Done(Outcome.NotOpen))
                else -> same
            }
            State.Stamped -> when {
                event == Event.Cancel -> cancelled()
                shape == Shape.Fetch && event == Event.Fetch -> Step(State.Fetching)
                shape == Shape.Send && event is Event.Section ->
                    Step(if (event.commits) State.Exported else State.Done(Outcome.Refused))
                shape == Shape.Local && event is Event.Section ->
                    if (event.commits) Step(State.Done(Outcome.Committed), listOf(Effect.Applied))
                    else Step(State.Done(Outcome.Refused))
                else -> same
            }
            State.Fetching -> when (event) {
                Event.Ok -> Step(State.Fetched)
                Event.Error -> Step(State.Done(Outcome.Failed))
                // Rethrown by the caller, never treated as an error.
                Event.Cancel -> cancelled()
                else -> same
            }
            State.Fetched -> when (event) {
                is Event.Section ->
                    if (event.commits) {
                        val effects = buildList {
                            add(Effect.Applied)
                            if (staged && event.migratedWithoutSeed) add(Effect.StagingRemoved)
                        }
                        Step(State.Done(Outcome.Applied), effects)
                    } else {
                        Step(State.Done(Outcome.Refused))
                    }
                // No suspension between Fetched and its section: a cancel signalled here is seen
                // after the section, where the gate decides. Modelled as the cancel winning.
                Event.Cancel -> cancelled()
                else -> same
            }
            State.Exported -> when (event) {
                is Event.Capture -> event.session?.let { Step(State.Bound(it)) } ?: Step(State.Done(Outcome.NotSent))
                // During the capture's lane wait.
                Event.Cancel -> cancelled()
                else -> same
            }
            is State.Bound -> when (event) {
                // The captured session is still the one sent.
                Event.CredentialReplaced -> same
                is Event.Dispatch -> Step(State.InFlight, listOf(Effect.Sent(state.session)))
                Event.Cancel -> cancelled()
                else -> same
            }
            State.InFlight -> when (event) {
                Event.Success -> Step(State.Completed(success = true))
                Event.Rejected -> Step(State.Completed(success = false))
                // Nothing applied; a staged value is kept.
                Event.Unknown -> Step(State.Done(Outcome.Unknown))
                // May land on the captured account (P8); nothing applied; a staged value is kept.
                Event.Cancel -> cancelled()
                else -> same
            }
            is State.Completed -> when (event) {
                // Synchronous from Completed to its section: a cancel is seen after it; the gate decides.
                is Event.ResultSection ->
                    if (event.commits) {
                        val effects = buildList {
                            add(Effect.Applied)
                            if (staged && state.success) add(Effect.StagingRemoved)
                        }
                        Step(State.Done(Outcome.Applied), effects)
                    } else {
                        Step(State.Done(Outcome.ResultRefused))
                    }
                else -> same
            }
        }
    }

    private fun cancelled() = Step(State.Done(Outcome.Cancelled))
}
