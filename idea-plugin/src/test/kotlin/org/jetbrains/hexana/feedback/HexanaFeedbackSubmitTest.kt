package org.jetbrains.hexana.feedback

import com.intellij.ide.Region
import org.junit.Assert.assertEquals
import org.junit.Test

class HexanaFeedbackSubmitTest {
    @Test
    fun everyKnownProductCodeHasItsTag() {
        val expected = mapOf(
            "IU" to "ij_idea1",
            "IC" to "ij_idea1",
            "IE" to "ij_idea1",
            "PS" to "ij_phpstorm1",
            "WS" to "ij_webstorm1",
            "PY" to "ij_pycharm1",
            "PC" to "ij_pycharm1",
            "PE" to "ij_pycharm1",
            "RM" to "ij_rubymine1",
            "OC" to "ij_appcode1",
            "CL" to "ij_clion1",
            "DB" to "ij_datagrip1",
            "GO" to "ij_goland1",
            "JBC" to "ij_code_with_me1",
            "DS" to "ij_dataspell1",
            "RD" to "ij_rider1",
            "RR" to "ij_rustrover1",
            "QA" to "ij_aqua1",
        )

        assertEquals(expected, expected.mapValues { (code, _) -> feedbackProductTag(code, "Some IDE") })
    }

    @Test
    fun clionNovaHasItsOwnTag() {
        assertEquals("ij_clion_nova1", feedbackProductTag("CL", "CLion Nova"))
        assertEquals("ij_clion1", feedbackProductTag("CL", "CLion"))
    }

    @Test
    fun novaInTheNameMattersOnlyForClion() {
        assertEquals("ij_idea1", feedbackProductTag("IU", "IntelliJ IDEA Nova"))
    }

    @Test
    fun unknownProductCodeIsUndefined() {
        assertEquals("undefined", feedbackProductTag("XX", "Some IDE"))
        assertEquals("undefined", feedbackProductTag("", "CLion Nova"))
    }

    @Test
    fun feedbackFromChinaGoesToTheChineseHost() {
        assertEquals("https://forms-service.jetbrains.com.cn/feedback", feedbackUrl(Region.CHINA))
    }

    @Test
    fun feedbackFromEveryOtherRegionGoesToTheUsualHost() {
        for (region in Region.entries - Region.CHINA) {
            assertEquals("Region $region", "https://forms-service.jetbrains.com/feedback", feedbackUrl(region))
        }
    }
}
