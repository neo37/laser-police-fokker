package com.laserpolice.fokker

import android.graphics.Bitmap

/** Размещение картинки на рабочем поле (мм, начало координат — левый-нижний угол). */
class LayoutItem(
    var name: String,
    var x: Double,
    var y: Double,
    var w: Double,
    var h: Double,
    var rot: Double = 0.0
) {
    var bitmap: Bitmap? = null
    var origW: Double = w   // база для множителя масштаба
    var origH: Double = h
}
