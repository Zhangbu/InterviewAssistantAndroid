package com.interviewassistant.android

import kotlin.math.abs

internal fun peakPercent(samples: ShortArray, count: Int): Int {
    var peak = 0
    for (index in 0 until count) {
        peak = maxOf(peak, abs(samples[index].toInt()))
    }
    return (peak * 100 + 32767) / 32768
}
