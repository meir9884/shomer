package com.shomer.core.camera

/** The four surround cameras, in the order they sit in the camera strip. */
enum class Cam(val slice: Int, val label: String) {
    REAR(0, "אחורית"), LEFT(1, "שמאל"), RIGHT(2, "ימין"), FRONT(3, "קדמית"),
}
