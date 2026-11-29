package me.rerere.rikkahub.data.orbis.body

import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class BodyAuthorCapacityTest {
    @Test fun authorCanAddDimensionsAndSetLongerNaturalChangeAndDrivePeriods() {
        val definition=BodyDefinition(dimensions=(0..20).map {BodyDimension("d$it","自定指标 $it")},
            rules=(0..70).map {BodyRule("rule_$it",mapOf("d0" to 1.0))},
            absence=BodyAbsence(graceMinutes=0,capHours=24*60,perHour=mapOf("d0" to 0.25)))
        BodyRules.validate(definition)
        var saved: String?=null
        val store=BodyDriveStore({saved},{saved=it})
        val owner=UUID.randomUUID().toString()
        val chat=UUID.randomUUID().toString()
        repeat(65) { index ->
            store.put(BodyDriveRule(UUID.randomUUID().toString(),owner,chat,"d0",80.0,"自行判断是否聊天。",
                cooldownMinutes=60*24*60),store.snapshot().revision,definition)
        }
        assertEquals(65,BodyDriveStore({saved},{saved=it}).list(owner,chat).size)
        assertEquals(21,definition.dimensions.size)
    }
}
