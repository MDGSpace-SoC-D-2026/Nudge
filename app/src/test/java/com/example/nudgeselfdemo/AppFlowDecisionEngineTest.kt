package com.example.nudgeselfdemo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppFlowDecisionEngineTest {

    @Test
    fun parseGoal_extractsWhatsAppAndRecipient() {
        val goal = AppFlowDecisionEngine.parseGoal("Send a WhatsApp message to Rahul")
        assertEquals(TargetApp.WHATSAPP, goal?.targetApp)
        assertEquals("Rahul", goal?.recipientName)
    }

    @Test
    fun parseGoal_extractsGmailAndRecipient() {
        val goal = AppFlowDecisionEngine.parseGoal("Send an email to Priya")
        assertEquals(TargetApp.GMAIL, goal?.targetApp)
        assertEquals("Priya", goal?.recipientName)
    }

    @Test
    fun parseGoal_handlesGenericAppGoalWithoutRecipient() {
        val wa = AppFlowDecisionEngine.parseGoal("Guide me on WhatsApp")
        assertEquals(TargetApp.WHATSAPP, wa?.targetApp)
        assertNull(wa?.recipientName)

        val gm = AppFlowDecisionEngine.parseGoal("Guide me on Gmail")
        assertEquals(TargetApp.GMAIL, gm?.targetApp)
        assertNull(gm?.recipientName)
    }

    @Test
    fun parseGoal_returnsNullForUnsupportedGoal() {
        assertNull(AppFlowDecisionEngine.parseGoal("Open camera"))
        assertNull(AppFlowDecisionEngine.parseGoal("   "))
    }
}
