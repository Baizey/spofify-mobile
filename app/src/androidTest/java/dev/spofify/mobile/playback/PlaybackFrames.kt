package dev.spofify.mobile.playback

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.MainTestClock
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.captureToImage
import java.io.File

/** Four consecutive Compose frames per input, cropped to the actual control. No system window capture. */
@OptIn(ExperimentalTestApi::class)
internal fun MainTestClock.capturePlaybackFrames(
    cache: File, series: String, control: SemanticsNodeInteraction, vararg events: Pair<String, () -> Unit>,
) {
    val markers = File(cache, "$series.tsv")
    markers.writeText("frame\tcompose_ms\tinput\n")
    val previous = autoAdvance
    autoAdvance = false
    val start = currentTime
    try {
        var index = 0
        for ((event, dispatch) in events) {
            dispatch()
            repeat(4) {
                advanceTimeByFrame()
                val name = "$series-${index++.toString().padStart(2, '0')}.png"
                val image = control.captureToImage().asAndroidBitmap()
                File(cache, name).outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                markers.appendText("$name\t${currentTime - start}\t$event\n")
            }
        }
    } finally {
        autoAdvance = previous
    }
}
