package com.io.iot.robot.base.presentation

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO

/** 部屋を写したように見せる、写真の代わり。 */
internal fun sampleJpeg(): ByteArray {
    val image = BufferedImage(640, 480, BufferedImage.TYPE_INT_RGB)
    val canvas = image.createGraphics()
    canvas.color = Color(0xCFD8DC)
    canvas.fillRect(0, 0, 640, 480)
    canvas.color = Color(0x8D6E63)
    canvas.fillRect(0, 320, 640, 160)
    canvas.color = Color.WHITE
    canvas.fillRect(270, 160, 100, 100)
    canvas.color = Color.BLACK
    canvas.fillRect(285, 175, 70, 70)
    canvas.dispose()
    return ByteArrayOutputStream().also { ImageIO.write(image, "jpg", it) }.toByteArray()
}
