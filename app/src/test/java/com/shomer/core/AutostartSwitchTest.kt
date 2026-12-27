package com.shomer.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Rows as BYD's autostart screen really reported them on the car (24.12.2026). */
class AutostartSwitchTest {
    private val screen = """
        <node text="Telegram Beta" resource-id="com.byd.appstartmanagement:id/text" package="com.byd.appstartmanagement" checked="false" bounds="[1089,293][1281,334]" />
        <node text="מופעל" resource-id="com.byd.appstartmanagement:id/select_button" package="com.byd.appstartmanagement" checked="true" bounds="[561,290][657,338]" />
        <node text="Waze" resource-id="com.byd.appstartmanagement:id/text" package="com.byd.appstartmanagement" checked="false" bounds="[1207,400][1281,441]" />
        <node text="מופעל" resource-id="com.byd.appstartmanagement:id/select_button" package="com.byd.appstartmanagement" checked="true" bounds="[561,397][657,445]" />
        <node text="Shomer" resource-id="com.byd.appstartmanagement:id/text" package="com.byd.appstartmanagement" checked="false" bounds="[1177,507][1281,548]" />
        <node text="כבוי" resource-id="com.byd.appstartmanagement:id/select_button" package="com.byd.appstartmanagement" checked="false" bounds="[561,504][657,552]" />
        <node text="הפעלה אוטומטית" resource-id="com.byd.appstartmanagement:id/text" package="com.byd.appstartmanagement" checked="false" bounds="[1060,614][1281,655]" />
        <node text="כבוי" resource-id="com.byd.appstartmanagement:id/select_button" package="com.byd.appstartmanagement" checked="false" bounds="[561,611][657,659]" />
    """

    @Test fun findsOnlyShomersOwnSwitch() {
        assertEquals(AutostartSwitch.Row(false, 609, 528), AutostartSwitch.find(screen))
    }

    @Test fun readsBlocked() {
        val blocked = screen.replace("checked=\"false\" bounds=\"[561,504]", "checked=\"true\" bounds=\"[561,504]")
        assertEquals(true, AutostartSwitch.find(blocked)?.blocked)
    }

    @Test fun neverPicksAnotherRowOrScreen() {
        assertNull(AutostartSwitch.find(screen.replace("\"Shomer\"", "\"Shomer Old\"")))
        assertNull(AutostartSwitch.find(screen.replace("package=\"com.byd.appstartmanagement\"", "package=\"com.other\"")))
        assertNull(AutostartSwitch.find(""))
    }
}
