package com.productionboard.scanner.live

import android.graphics.Bitmap
import com.productionboard.scanner.ocr.OCRProvider
import com.productionboard.scanner.ocr.OCRResult
import com.productionboard.scanner.processing.OcrPreprocessor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.opencv.android.Utils
import org.opencv.core.*
import org.opencv.imgproc.Imgproc
import kotlin.math.*

data class MagnetBox(val x: Double, val y: Double, val w: Double, val h: Double, val score: Double)
data class BoardCandidate(val box: MagnetBox, val number: OCRResult, val customer: OCRResult, val crop: Bitmap)

/** Generic printed magnet geometry; no customer or project images embedded. */
class BoardFrameScanner(private val ocr: OCRProvider) {
    fun detect(bitmap: Bitmap): List<MagnetBox> {
        val rgba = Mat(); val rgb = Mat(); val hsv = Mat(); val blue = Mat()
        val resized = Mat(); val template = Mat.zeros(26, 96, CvType.CV_8UC1)
        try {
            Utils.bitmapToMat(bitmap, rgba)
            Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB)
            Imgproc.cvtColor(rgb, hsv, Imgproc.COLOR_RGB2HSV)
            Core.inRange(hsv, Scalar(90.0,45.0,30.0), Scalar(145.0,255.0,255.0), blue)
            val width = min(bitmap.width,900)
            val height = (bitmap.height.toDouble()*width/bitmap.width).roundToInt()
            Imgproc.resize(blue,resized,Size(width.toDouble(),height.toDouble()))
            val rectangles = listOf(Rect(1,0,94,1),Rect(1,24,94,2),Rect(2,4,24,7),
                Rect(28,4,10,7),Rect(67,4,10,7),Rect(28,14,6,8),Rect(49,14,7,8),Rect(73,14,8,8))
            rectangles.forEach { rect -> val region=template.submat(rect); try { region.setTo(Scalar(255.0)) } finally {region.release()} }
            val hits = mutableListOf<MagnetBox>()
            val low=max(42.0,width*.055); val high=width*.985
            val widths=(0..30).map { (low*(high/low).pow(it/30.0)).toInt() }.distinct()
            for (w in widths) for (ratio in listOf(3.45,3.72,4.05)) {
                val h=(w/ratio).toInt()
                if(w>width || h>=height || h<1) continue
                val scaled=Mat(); val response=Mat()
                try {
                    Imgproc.resize(template,scaled,Size(w.toDouble(),h.toDouble()),0.0,0.0,Imgproc.INTER_AREA)
                    Imgproc.matchTemplate(resized,scaled,response,Imgproc.TM_CCOEFF_NORMED)
                    for (i in 0 until 22) {
                        val peak=Core.minMaxLoc(response)
                        if(peak.maxVal<.58 || !peak.maxVal.isFinite()) break
                        val x=peak.maxLoc.x.toInt(); val y=peak.maxLoc.y.toInt()
                        hits.add(MagnetBox(x.toDouble()/width,y.toDouble()/height,w.toDouble()/width,h.toDouble()/height,peak.maxVal))
                        val x0=max(0,x-w/2); val y0=max(0,y-h/2)
                        val x1=min(response.cols(),x+w/2+1); val y1=min(response.rows(),y+h/2+1)
                        val region=response.submat(Rect(x0,y0,x1-x0,y1-y0))
                        try {region.setTo(Scalar(-1.0))} finally {region.release()}
                    }
                } finally { scaled.release();response.release() }
            }
            val kept=mutableListOf<MagnetBox>()
            for (b in hits.sortedByDescending{it.score}) {
                if(kept.none { a -> abs(b.x+b.w/2-a.x-a.w/2)<=max(a.w,b.w)*.45 &&
                    abs(b.y+b.h/2-a.y-a.h/2)<=max(a.h,b.h)*.48 }) kept.add(b)
            }
            return kept.sortedWith(compareBy<MagnetBox>{it.y}.thenBy{it.x})
        } finally {rgba.release();rgb.release();hsv.release();blue.release();resized.release();template.release()}
    }

    suspend fun scan(bitmap: Bitmap): List<BoardCandidate> = withContext(Dispatchers.Default) {
        val results=mutableListOf<BoardCandidate>()
        try {
            for (b in detect(bitmap)) {
                val card=crop(bitmap,b,0.0,0.0,1.0,1.0)
                try {
                    val number=read(card,.02,.42,.30,.94,"0123456789",true)
                    val customer=read(card,.38,.12,.69,.49,"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz &",false)
                    results.add(BoardCandidate(b,number,customer,card))
                } catch(t:Throwable) { card.recycle();throw t }
            }
            results
        } catch(t:Throwable) {results.forEach{it.crop.recycle()};throw t}
    }

    private fun crop(image:Bitmap,b:MagnetBox,x0:Double,y0:Double,x1:Double,y1:Double):Bitmap {
        val x=((b.x+b.w*x0)*image.width).toInt().coerceIn(0,image.width-1)
        val y=((b.y+b.h*y0)*image.height).toInt().coerceIn(0,image.height-1)
        val right=((b.x+b.w*x1)*image.width).toInt().coerceIn(x+1,image.width)
        val bottom=((b.y+b.h*y1)*image.height).toInt().coerceIn(y+1,image.height)
        val result=Bitmap.createBitmap(image,x,y,right-x,bottom-y)
        return if(result===image) image.copy(Bitmap.Config.ARGB_8888,false) else result
    }
    private suspend fun read(card:Bitmap,x0:Double,y0:Double,x1:Double,y1:Double,whitelist:String,digits:Boolean):OCRResult {
        val patch=crop(card,MagnetBox(0.0,0.0,1.0,1.0,1.0),x0,y0,x1,y1)
        val scaled=if(patch.width<600) Bitmap.createScaledBitmap(patch,600,(patch.height*600.0/patch.width).roundToInt().coerceAtLeast(3),true) else patch
        try {
            suspend fun run(adaptive:Boolean):OCRResult {
                val clean=if(adaptive) OcrPreprocessor.adaptive(scaled) else OcrPreprocessor.otsu(scaled)
                return try {ocr.recognize(clean,whitelist)} finally {clean.recycle()}
            }
            val first=run(false)
            fun valid(r:OCRResult)=if(digits) validJobNumber(r.text.trim().replace(Regex("\\s+"),"")) else r.text.isNotBlank()
            if(valid(first)&&first.confidence>=65f) return first
            val second=run(true)
            return if((valid(second)&&!valid(first)) || (valid(second)==valid(first)&&second.confidence>first.confidence)) second else first
        } finally {if(scaled!==patch) scaled.recycle();patch.recycle()}
    }
}
