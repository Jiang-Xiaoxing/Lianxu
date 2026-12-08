package app.lianxu.independent

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class MoodHeroUiTest {
    @get:Rule val ui=createComposeRule()
    @Test fun bothPaperThemesUsePlainPaperUntilWeatherIsAvailable(){
        var dark by mutableStateOf(false)
        var current by mutableStateOf<MoodSky?>(null)
        ui.setContent {
            LianxuTheme(dark) {
                Box(Modifier.fillMaxSize().background(Chrome)){
                    MoodHero(null,current,null,0L){_,_->true}
                }
            }
        }
        ui.onNodeWithText("换").assertDoesNotExist()
        ui.onNodeWithText(RelationTemplate.STEADY.label, substring = true).assertDoesNotExist()
        ui.onNodeWithText("此刻很安静").assertIsDisplayed()
        for(night in listOf(false,true)){
            ui.runOnIdle{dark=night}
            val samples=mutableSetOf<Int>()
            val states=listOf(null)+MoodSky.entries
            for(s in states){
                ui.runOnIdle{current=s}
                val rendered=ui.onNodeWithTag("mood-hero").assertIsDisplayed().captureToImage().toPixelMap()
                val wash=rendered[rendered.width/2,rendered.height/4]
                val paper=rendered[rendered.width-1,rendered.height-1]
                val top=rendered[rendered.width/2,0]
                assertEquals(paper.red,top.red,2f/255)
                assertEquals(paper.green,top.green,2f/255)
                assertEquals(paper.blue,top.blue,2f/255)
                samples+=(wash.value shr 32).toInt()
                assertTrue(if(night)paper.luminance()<.15f && wash.luminance()<.4f else paper.luminance()>.75f && wash.luminance()>.55f)
            }
            assertEquals(states.size,samples.size)
        }
    }
}
