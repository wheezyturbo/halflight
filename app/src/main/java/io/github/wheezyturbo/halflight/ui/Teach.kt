package io.github.wheezyturbo.halflight.ui

import io.github.wheezyturbo.halflight.Guide
import io.github.wheezyturbo.halflight.Res
import io.github.wheezyturbo.halflight.Settings

/** Short explanations and shots to try, for someone new to filming. */
object Teach {
    class Card(val title: String, val body: String)

    val cards = mapOf(
        "SHUTTER" to Card("Shutter", "How long each frame gathers light. Half the frame time gives the motion blur we know from films, so at 24 frames that is about 1/50.\n\nA faster shutter makes movement sharp and jumpy. Under room lights, stay on 1/50 or 1/100 so the picture doesn't flicker.\n\nThe A button keeps it at the natural setting for your frame rate."),
        "ISO" to Card("ISO", "How much the sensor's signal is turned up. Low is clean, high is bright but grainy.\n\nLeave it on A while you learn. Before a take where the light changes, like walking past a window, turn A off so the brightness stays put."),
        "BRIGHT" to Card("Brightness", "Makes the automatic picture darker or lighter, in thirds of a stop.\n\nFor a moody look, try minus 2 or 3. A slightly dark shot nearly always looks better than one with a burnt white sky."),
        "WHITE" to Card("White balance", "The colour the camera treats as white, in kelvin. Low numbers suit lamps, high numbers suit shade.\n\nTo warm up a daylight shot, set it by hand and go above 6000. To cool it, go under 4800."),
        "TINT" to Card("Tint", "Moves colour between green and magenta. Use it when tube lights or LEDs make skin look sickly. Most shots need none."),
        "FOCUS" to Card("Focus", "On A, the camera follows what's in front of it. Tap the picture to hold focus on one thing.\n\nTurn A off to set the distance yourself, then turn on the focus outline to see which edges are sharp. Hold the A mark or B mark button to save a distance, and tap it to glide there while recording."),
        "ZOOM" to Card("Zoom", "This crops the picture, so quality drops as you go in. Walking closer or changing lens looks better."),
        "LOOK" to Card("Looks", "The colour style of the clip. You can save it into the clip, or save a flat log clip and add the look later in an editor."),
        "PEAK" to Card("Focus outline", "Draws a bright line around the edges that are in focus. Best with focus set by hand."),
        "ZEBRA" to Card("Zebra stripes", "Stripes mark the parts that are about to turn pure white. A few on a lamp are fine. On a face or the sky, lower the brightness."),
        "FALSE" to Card("Exposure colours", "Paints the picture by brightness. Green is middle grey and pink is where light skin usually sits. Darker skin belongs between the green and the grey just under it. Red has no detail left."),
    )

    class Idea(val title: String, val how: String, val setUp: (Settings) -> Settings)

    val ideas = listOf(
        Idea("Slow push in", "Stand two steps back, tuck your elbows in and walk forward very slowly, heel to toe. Keep something close to the lens on one side, like a leaf or a door frame. Hold for 8 seconds.") {
            it.copy(fps = 24, slowTo = 0, naturalShutter = true, steadyLens = true, lookId = "clean")
        },
        Idea("Golden hour outline", "Film in the last hour before sunset with the sun behind your subject. Tap their face, then lower the brightness until the edge of light on their hair glows.") {
            it.copy(fps = 24, slowTo = 0, evThirds = -3, autoIso = true, lookId = "amber", autoWhite = false, kelvin = 6200)
        },
        Idea("Half-speed details", "Pouring tea, rain on a window, hands at work. Get close, keep still and let the subject move. This films 60 frames and plays them at 24, so there is no sound.") {
            it.copy(fps = 60, slowTo = 24, naturalShutter = true, lookId = "clean")
        },
        Idea("Night street", "Look for coloured signs and wet ground. Lean on a wall to stay steady. Let the shadows go black.") {
            it.copy(fps = 24, slowTo = 0, evThirds = -4, autoIso = true, maxAutoIso = 3200, lookId = "neon")
        },
        Idea("Focus glide", "Put something close on one side and something far on the other. With focus set by hand, save mark A on the near one and mark B on the far one. Record, wait three seconds, then tap B.") {
            it.copy(fps = 24, slowTo = 0, autoFocus = false, peaking = true)
        },
        Idea("Reel in upright frame", "Hold the phone upright and keep faces in the top third. Film five shots of three seconds each: wide, closer, hands, face, wide.") {
            it.copy(res = Res.FHD, fps = 30, slowTo = 0, guide = Guide.OFF, thirds = true)
        },
    )
}
