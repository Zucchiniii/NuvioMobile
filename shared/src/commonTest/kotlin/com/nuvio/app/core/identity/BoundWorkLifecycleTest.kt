package com.nuvio.app.core.identity

import com.nuvio.app.core.identity.BoundWorkLifecycle.Effect
import com.nuvio.app.core.identity.BoundWorkLifecycle.Event
import com.nuvio.app.core.identity.BoundWorkLifecycle.IdentityChange
import com.nuvio.app.core.identity.BoundWorkLifecycle.Outcome
import com.nuvio.app.core.identity.BoundWorkLifecycle.Shape
import com.nuvio.app.core.identity.BoundWorkLifecycle.State
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * W4 (docs/batch-scope-identity-spec.md, 10.3, "Lifecycle", r4-14): `BoundWorkLifecycle`, the
 * three shapes, every sequence of up to six events in a world of two accounts on one slot plus a
 * second slot, against the four properties:
 *  1. a request uses only its captured session;
 *  2. no section applies under another identity;
 *  3. every state reaches Done on its terminal event;
 *  4. a staged value is removed only by a result section under its own stamp after Seeded (the
 *     send succeeded) or MigratedWithoutSeed (the pull's apply established it).
 * Breaks: read the live session at Dispatch (1); drop the verdict in a section (2); omit a
 * terminal edge, Fetching + Error (3); remove staging at Exported (4).
 */
class BoundWorkLifecycleTest {

    private data class Identity(val account: String, val slot: Int)

    /** What the test drives; the harness turns each into the type's event from the world. */
    private enum class Input {
        StampNull, Stamp, Cancel, ChangeSlot, ChangeAccount, Replace,
        Fetch, Ok, Error, Section, SectionMigrated,
        Capture, Dispatch, Success, Rejected, Unknown, ResultSection,
    }

    private val common = listOf(Input.StampNull, Input.Stamp, Input.Cancel, Input.ChangeSlot, Input.ChangeAccount, Input.Replace)

    private fun alphabet(shape: Shape): List<Input> = common + when (shape) {
        Shape.Fetch -> listOf(Input.Fetch, Input.Ok, Input.Error, Input.Section, Input.SectionMigrated)
        Shape.Send -> listOf(Input.Section, Input.Capture, Input.Dispatch, Input.Success, Input.Rejected, Input.Unknown, Input.ResultSection)
        Shape.Local -> listOf(Input.Section)
    }

    private data class World(
        val shape: Shape,
        val staged: Boolean,
        val state: State = State.Start,
        val live: Identity = Identity("A", 1),
        val session: Long = 1,
        val stampId: Identity? = null,
        val captured: Long? = null,
    )

    private class Problems {
        val found = mutableListOf<String>()
        var sequences = 0
    }

    /** One input: the world after it (null when it changes nothing at all) and a check of its effects. */
    private fun apply(world: World, input: Input, path: List<Input>, problems: Problems): World? {
        val stamped = world.stampId != null && world.live == world.stampId
        var next = world
        val event: Event = when (input) {
            Input.StampNull -> Event.Stamp(open = false)
            Input.Stamp -> Event.Stamp(open = true)
            Input.Cancel -> Event.Cancel
            Input.ChangeSlot -> {
                next = next.copy(live = next.live.copy(slot = if (next.live.slot == 1) 2 else 1))
                Event.IdentityChanged(IdentityChange.OtherSlot)
            }
            Input.ChangeAccount -> {
                // Same slot, the other account: a new session.
                next = next.copy(live = next.live.copy(account = if (next.live.account == "A") "B" else "A"), session = next.session + 1)
                Event.IdentityChanged(IdentityChange.SameSlotOtherAccount)
            }
            Input.Replace -> {
                next = next.copy(session = next.session + 1)
                Event.CredentialReplaced
            }
            Input.Fetch -> Event.Fetch
            Input.Ok -> Event.Ok
            Input.Error -> Event.Error
            Input.Section -> Event.Section(commits = stamped)
            Input.SectionMigrated -> Event.Section(commits = stamped, migratedWithoutSeed = true)
            Input.Capture -> Event.Capture(session = if (stamped) world.session else null)
            Input.Dispatch -> Event.Dispatch(liveSession = world.session)
            Input.Success -> Event.Success
            Input.Rejected -> Event.Rejected
            Input.Unknown -> Event.Unknown
            Input.ResultSection -> Event.ResultSection(commits = stamped)
        }
        val step = BoundWorkLifecycle.step(world.shape, world.staged, world.state, event)
        val where = "${world.shape} staged=${world.staged} $path+$input from ${world.state}"

        // 3 (absorbing end): once Done, nothing changes.
        if (world.state is State.Done && step.state != world.state) problems.found += "$where: left Done"
        // Identity changes and credential replacement never change the state (the next section refuses).
        if (event is Event.IdentityChanged || event == Event.CredentialReplaced) {
            if (step.state != world.state) problems.found += "$where: an identity or credential change moved the state"
        }
        step.effects.forEach { effect ->
            when (effect) {
                // 2: a section applies only under its own stamp's identity.
                Effect.Applied -> if (!stamped) problems.found += "$where: applied under another identity"
                // 1: the request uses the session captured for the stamp.
                is Effect.Sent -> if (effect.session != world.captured) problems.found += "$where: sent with session ${effect.session}, captured ${world.captured}"
                // 4: removal only by its own stamp's result after Seeded, or a migrating apply.
                Effect.StagingRemoved -> {
                    val seeded = event is Event.ResultSection && world.state == State.Completed(success = true)
                    val migrated = event is Event.Section && event.migratedWithoutSeed && world.state == State.Fetched
                    if (!world.staged || !stamped || !(seeded || migrated)) problems.found += "$where: staging removed"
                }
            }
        }
        if (step.state == State.Stamped && world.state == State.Start) next = next.copy(stampId = world.live)
        if (step.state is State.Bound && world.state == State.Exported) next = next.copy(captured = world.session)
        next = next.copy(state = step.state)
        return if (next == world && step.effects.isEmpty()) null else next
    }

    private fun explore(world: World, depth: Int, path: List<Input>, problems: Problems) {
        problems.sequences++
        if (world.state is State.Done) {
            // Absorbing: every input is checked once from here (apply reports a state change).
            alphabet(world.shape).forEach { input -> apply(world, input, path, problems) }
            return
        }
        // 3: every reachable live state has a terminal event, and each reaches Done with its outcome.
        val terminals = terminalEvents(world.shape, world.state)
        if (terminals.isEmpty()) problems.found += "${world.shape} $path: ${world.state} has no terminal event"
        terminals.forEach { (event, outcome) ->
            val reached = BoundWorkLifecycle.step(world.shape, world.staged, world.state, event).state
            if (reached != State.Done(outcome)) problems.found += "${world.shape} $path: ${world.state} + $event reached $reached"
        }
        if (depth == MAX_EVENTS) return
        alphabet(world.shape).forEach { input ->
            val next = apply(world, input, path, problems) ?: return@forEach
            explore(next, depth + 1, path + input, problems)
        }
    }

    @Test
    fun exhaustive() {
        val problems = Problems()
        Shape.entries.forEach { shape ->
            listOf(false, true).forEach { staged -> explore(World(shape, staged), 0, emptyList(), problems) }
        }
        println("[BoundWorkLifecycleTest] sequences=${problems.sequences}")
        assertEquals(emptyList(), problems.found.take(5), "${problems.found.size} problems over ${problems.sequences} sequences")
        assertTrue(problems.sequences > 1_000, "the enumeration ran (${problems.sequences})")
    }

    /** 10.3's table: the terminal events of every live state, each reaching Done with its outcome. */
    private fun terminalEvents(shape: Shape, state: State): List<Pair<Event, Outcome>> = when (state) {
        State.Start -> listOf(Event.Stamp(open = false) to Outcome.NotOpen)
        State.Stamped -> listOf(Event.Cancel to Outcome.Cancelled) + when (shape) {
            Shape.Local -> listOf(Event.Section(true) to Outcome.Committed, Event.Section(false) to Outcome.Refused)
            Shape.Send -> listOf(Event.Section(false) to Outcome.Refused)
            Shape.Fetch -> emptyList()
        }
        State.Fetching -> listOf(Event.Error to Outcome.Failed, Event.Cancel to Outcome.Cancelled)
        State.Fetched -> listOf(Event.Section(true) to Outcome.Applied, Event.Section(false) to Outcome.Refused, Event.Cancel to Outcome.Cancelled)
        State.Exported -> listOf(Event.Capture(null) to Outcome.NotSent, Event.Cancel to Outcome.Cancelled)
        is State.Bound -> listOf(Event.Cancel to Outcome.Cancelled)
        State.InFlight -> listOf(Event.Unknown to Outcome.Unknown, Event.Cancel to Outcome.Cancelled)
        is State.Completed -> listOf(Event.ResultSection(true) to Outcome.Applied, Event.ResultSection(false) to Outcome.ResultRefused)
        is State.Done -> emptyList()
    }

    /** Property 3 by name: every live state of every shape reaches Done on each of its terminal events. */
    @Test
    fun everyStateReachesDoneOnItsTerminalEvent() {
        val states = listOf(
            State.Start, State.Stamped, State.Fetching, State.Fetched, State.Exported, State.Bound(1), State.InFlight,
            State.Completed(true), State.Completed(false),
        )
        Shape.entries.forEach { shape ->
            states.forEach { state ->
                terminalEvents(shape, state).forEach { (event, outcome) ->
                    assertEquals(State.Done(outcome), BoundWorkLifecycle.step(shape, true, state, event).state, "$shape $state $event")
                }
            }
        }
    }

    /** The S path end to end: the captured session is sent although the credential was replaced. */
    @Test
    fun aSendUsesItsCapturedSession() {
        var state: State = State.Start
        fun go(event: Event) = BoundWorkLifecycle.step(Shape.Send, true, state, event).also { state = it.state }
        go(Event.Stamp(true))
        go(Event.Section(true))
        go(Event.Capture(7))
        go(Event.CredentialReplaced)
        assertEquals(listOf<Effect>(Effect.Sent(7)), go(Event.Dispatch(liveSession = 8)).effects)
        go(Event.Success)
        assertEquals(listOf(Effect.Applied, Effect.StagingRemoved), go(Event.ResultSection(true)).effects)
        assertIs<State.Done>(state)
    }

    private companion object {
        const val MAX_EVENTS = 6
    }
}
