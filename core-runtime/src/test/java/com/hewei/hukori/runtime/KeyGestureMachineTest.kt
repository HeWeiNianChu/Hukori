package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test

class KeyGestureMachineTest {
    private val hits = ArrayList<KeyGestureMachine.Match>()
    private val machine = KeyGestureMachine { hits.add(it); true }
    private fun chord(vararg codes: Int, mode: KeyChordMode = KeyChordMode.SIMULTANEOUS) =
        KeyChord(members = codes.map { KeyMember(button = KeyButton(code = it)) }, mode = mode)
    private fun row(id: String, gesture: KeyGesture = KeyGesture.SINGLE, steps: List<KeyChord> = listOf(chord(25)),
        independent: Boolean = false, intercept: Boolean = false, deviceMode: KeyDeviceMode = KeyDeviceMode.SAME_DEVICE) =
        KeyGestureMachine.Subscription("rule",id,if(steps.size>1)KeyTriggers.SEQUENCE else if(steps.single().members.size>1)KeyTriggers.CHORD else KeyTriggers.SINGLE,
            KeyTriggerConfiguration(gesture,steps,if(independent)KeyConflict.INDEPENDENT else KeyConflict.COMPLEX_FIRST,intercept,deviceMode=deviceMode))
    private fun input(code: Int, down: Boolean, at: Long, stroke: Long = 1, device: Int = 0, internal: Boolean = true,
        repeat: Boolean = false, canceled: Boolean = false) = machine.feed(KeyGestureMachine.Input(code,down,at,stroke,deviceId=device,internal=internal,repeat=repeat,canceled=canceled))
    private fun click(code: Int, at: Long, stroke: Long = 1) { input(code,true,at,stroke); input(code,false,at+20,stroke) }
    @Test fun singleDoesNotWaitWithoutCompetingGesture() { machine.configure(listOf(row("single"))); click(25,100); assertEquals(listOf("single"),hits.map { it.subscription.triggerId }); assertNull(machine.nextDeadline()) }
    @Test fun doubleRequiresSecondCompleteReleaseAndSuppressesSingle() {
        machine.configure(listOf(row("single"),row("double",KeyGesture.DOUBLE)))
        click(25,100); assertTrue(hits.isEmpty()); input(25,true,250,2); assertTrue(hits.isEmpty()); input(25,false,290,2)
        assertEquals(listOf("double"),hits.map { it.subscription.triggerId }); machine.deadline(2000); assertEquals(1,hits.size)
    }
    @Test fun expiredDoubleDeliversOriginalSingleExactlyOnce() {
        machine.configure(listOf(row("single"),row("double",KeyGesture.DOUBLE)))
        click(25,100); machine.deadline(419); assertTrue(hits.isEmpty()); machine.deadline(420)
        assertEquals(120,hits.single().at); machine.deadline(800); assertEquals(1,hits.size)
    }
    @Test fun doubleAcceptsDownExactlyAtWindowBoundary() {
        machine.configure(listOf(row("double",KeyGesture.DOUBLE))); click(25,100); input(25,true,420,2); input(25,false,500,2); assertEquals(1,hits.size)
    }
    @Test fun longIsOnceAndSuppressesReleaseClickIncludingBoundary() {
        machine.configure(listOf(row("single"),row("long",KeyGesture.LONG))); input(25,true,100); machine.deadline(600)
        assertEquals("long",hits.single().subscription.triggerId); input(25,true,700,1,repeat=true); input(25,false,900); machine.deadline(2000); assertEquals(1,hits.size)
        hits.clear(); input(25,true,3000,2); input(25,false,3500,2); assertEquals("long",hits.single().subscription.triggerId)
    }
    @Test fun autoRepeatIsNotAnotherClick() {
        machine.configure(listOf(row("double",KeyGesture.DOUBLE))); input(25,true,100); input(25,true,120,1,repeat=true); input(25,false,150); machine.deadline(500); assertTrue(hits.isEmpty())
    }
    @Test fun chordWaitsForAllReleasesAndSupportsThreeMembers() {
        machine.configure(listOf(row("combo",steps=listOf(chord(24,25,26)))))
        input(24,true,100,1); input(25,true,110,2); input(26,true,130,3); input(24,false,180,1); input(26,false,200,3); assertTrue(hits.isEmpty())
        input(25,false,220,2); assertEquals(setOf(1L,2L,3L),hits.single().strokes)
    }
    @Test fun chordWindowUsesOriginalTimesAndRejectsLateMembers() {
        machine.configure(listOf(row("combo",steps=listOf(chord(24,25)))))
        input(24,true,100,1); input(25,true,251,2); input(25,false,280,2); input(24,false,300,1); assertTrue(hits.isEmpty())
    }
    @Test fun heldPrefixCanStayDownAcrossDoubleClick() {
        machine.configure(listOf(row("combo",KeyGesture.DOUBLE,listOf(chord(113,29,mode=KeyChordMode.HELD_PREFIX)))))
        input(113,true,100,1); click(29,700,2); assertTrue(hits.isEmpty()); click(29,900,3); assertEquals(1,hits.size)
        input(113,false,1000,1); assertEquals(1,hits.size)
    }
    @Test fun complexPriorityAndIndependentArePerTrigger() {
        machine.configure(listOf(row("single"),row("independent",independent=true),row("combo",steps=listOf(chord(24,25)))))
        input(25,true,100,1); input(24,true,110,2); input(25,false,140,1); assertEquals(listOf("independent"),hits.map{it.subscription.triggerId})
        input(24,false,160,2); assertEquals(setOf("independent","combo"),hits.map{it.subscription.triggerId}.toSet())
    }
    @Test fun sequenceCompletesEachClickAndReleasesSuppressedPrefixOnTimeout() {
        machine.configure(listOf(row("single"),row("sequence",steps=listOf(chord(25),chord(24)))))
        click(25,100,1); assertTrue(hits.isEmpty()); input(24,true,300,2); assertTrue(hits.isEmpty()); input(24,false,340,2)
        assertEquals("sequence",hits.single().subscription.triggerId)
        hits.clear(); click(25,2000,3); machine.deadline(2820); assertEquals("single",hits.single().subscription.triggerId)
    }
    @Test fun mismatchingSequenceAllowsSingleImmediately() {
        machine.configure(listOf(row("single"),row("sequence",steps=listOf(chord(25),chord(24)))))
        click(25,100,1); click(26,200,2); assertEquals("single",hits.single().subscription.triggerId)
    }
    @Test fun separateExternalKeyboardsDoNotCreateChordButInternalKeysCan() {
        machine.configure(listOf(row("combo",steps=listOf(chord(24,25)))))
        input(24,true,100,1,10,false); input(25,true,110,2,11,false); input(24,false,130,1,10,false); input(25,false,140,2,11,false); assertTrue(hits.isEmpty())
        input(24,true,200,3,10,true); input(25,true,210,4,11,true); input(24,false,230,3,10,true); input(25,false,240,4,11,true); assertEquals(1,hits.size)
    }
    @Test fun cancelDoesNotTurnPendingGestureIntoClickAndRemovesDeadline() {
        machine.configure(listOf(row("single"),row("double",KeyGesture.DOUBLE))); click(25,100); machine.cancel(setOf(1)); machine.deadline(1000)
        assertTrue(hits.isEmpty()); assertEquals(KeyGestureMachine.Snapshot(0,0,0,0,null),machine.snapshot())
    }
    @Test fun staleReleaseCannotFinishNewStroke() {
        machine.configure(listOf(row("single"))); input(25,true,100,1); machine.clear(); input(25,true,200,2); input(25,false,250,1); assertTrue(hits.isEmpty()); input(25,false,300,2); assertEquals(1,hits.size)
    }
    @Test fun rejectedComplexDispatchDoesNotSuppressSingle() {
        val got=ArrayList<String>();val m=KeyGestureMachine { got.add(it.subscription.triggerId);it.subscription.triggerId!="double" }
        m.configure(listOf(row("single"),row("double",KeyGesture.DOUBLE)))
        listOf(KeyGestureMachine.Input(25,true,100,1),KeyGestureMachine.Input(25,false,120,1),KeyGestureMachine.Input(25,true,200,2),KeyGestureMachine.Input(25,false,220,2)).forEach(m::feed)
        assertTrue(got.contains("single"));assertEquals(1,m.rejected)
    }
    @Test fun everySingleAndChordGestureHasOneAccurateOccurrence() {
        for(combo in listOf(false,true))for(gesture in KeyGesture.entries) {
            hits.clear();val steps=listOf(if(combo)chord(24,25)else chord(25))
            machine.configure(listOf(row("test",gesture,steps)))
            if(combo)input(24,true,100,1)
            input(25,true,110,2)
            if(gesture==KeyGesture.DOWN)assertEquals(1,hits.size)else assertTrue(hits.isEmpty())
            if(gesture==KeyGesture.LONG)machine.deadline(610)
            if(combo)input(24,false,620,1)
            input(25,false,630,2)
            if(gesture==KeyGesture.DOUBLE) {
                assertTrue(hits.isEmpty());if(combo)input(24,true,700,3);input(25,true,710,4)
                if(combo)input(24,false,740,3);input(25,false,750,4)
            }
            machine.deadline(2000)
            assertEquals("combo=$combo gesture=$gesture",1,hits.size)
        }
    }
    @Test fun longChordCancelsAtFirstRelease() {
        machine.configure(listOf(row("long",KeyGesture.LONG,listOf(chord(24,25)))))
        input(24,true,100,1);input(25,true,110,2);input(24,false,200,1);machine.deadline(700);input(25,false,800,2);assertTrue(hits.isEmpty())
    }
    @Test fun longSingleHoldNeverRestartsTheDoubleWindow() {
        machine.configure(listOf(row("single"),row("double",KeyGesture.DOUBLE)))
        click(25,100,1);input(25,true,250,2);machine.deadline(900);input(25,false,1000,2)
        assertEquals(listOf("double"),hits.map{it.subscription.triggerId})
    }
    @Test fun mixedDeviceAssociationDoesNotJoinTwoExternalKeyboards() {
        val step=KeyChord(members=listOf(KeyMember(button=KeyButton(code=113)),KeyMember(button=KeyButton(code=29)),KeyMember(button=KeyButton(KeyInputKind.MOUSE,1))))
        machine.configure(listOf(row("mixed",steps=listOf(step),deviceMode=KeyDeviceMode.KEYBOARD_MOUSE)))
        input(113,true,100,1,10,false);input(29,true,110,2,11,false)
        input(0x10001,true,120,3,12,false);input(0x10001,false,150,3,12,false);input(113,false,160,1,10,false);input(29,false,170,2,11,false)
        assertTrue(hits.isEmpty())
    }
    @Test fun oneMouseFrameArbitratesItsWholeChordBeforeAnySingle() {
        machine.configure(listOf(row("single",KeyGesture.DOWN,listOf(chord(0x10001))),row("chord",KeyGesture.DOWN,listOf(chord(0x10001,0x10002)))))
        machine.feedBatch(listOf(KeyGestureMachine.Input(0x10001,true,100,1),KeyGestureMachine.Input(0x10002,true,100,2)))
        assertEquals(listOf("chord"),hits.map{it.subscription.triggerId})
    }

    @Test fun identicalTriggersInOneRuleShareOneOccurrenceAndRetainEveryTriggerId() {
        val first=row("one")
        machine.configure(listOf(first,first.copy(triggerId="two"),first.copy(ruleId="other",triggerId="three")))
        click(25,100)
        assertEquals(2,hits.size)
        assertEquals(listOf("one","two"),hits.first().triggerIds)
        assertEquals(listOf("three"),hits.last().triggerIds)
    }
    @Test fun screenRestrictionDoesNotCancelAnAnyScreenGesture() {
        val always=row("always",KeyGesture.DOUBLE)
        machine.configure(listOf(always,always.copy(triggerId="on",config=always.config.copy(screen=KeyScreen.ON))))
        click(25,100);machine.restrictScreen(false,false)
        machine.feed(KeyGestureMachine.Input(25,true,250,2,interactive=false,unlocked=false))
        machine.feed(KeyGestureMachine.Input(25,false,280,2,interactive=false,unlocked=false))
        assertEquals(listOf("always"),hits.map{it.subscription.triggerId})
    }
    @Test fun unrelatedSequenceMismatchDoesNotRetainAnUnindexedPressedKey() {
        machine.configure(listOf(row("sequence",steps=listOf(chord(25),chord(24)))))
        click(25,100);input(26,true,200,2)
        assertEquals(0,machine.snapshot().pressed);assertEquals(0,machine.snapshot().lanes)
    }
}
