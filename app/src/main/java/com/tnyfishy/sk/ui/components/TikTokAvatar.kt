package com.tnyfishy.sk.ui.components

import android.content.Context
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Group
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import com.tnyfishy.sk.AppConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

object AvatarCache {
    private const val MAX_IMAGE_BYTES = 2 * 1024 * 1024
    private const val MAX_DISK_FILES = 250
    private val memCache = object : LruCache<String, ImageBitmap>(120) {}
    private val inFlight = ConcurrentHashMap<String, Deferred<ImageBitmap?>>()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val diskWritesSincePrune = java.util.concurrent.atomic.AtomicInteger(0)

    fun getMemory(url: String): ImageBitmap? =
        if (url.isBlank()) null else memCache.get(url)

    suspend fun load(context: Context, url: String): ImageBitmap? {
        if (url.isBlank() || !url.startsWith("http", ignoreCase = true)) return null
        memCache.get(url)?.let { return it }

        val appCtx = context.applicationContext
        val deferred = inFlight.computeIfAbsent(url) { key ->
            ioScope.async {
                try {
                    loadFromDiskOrNetwork(appCtx, key)
                } finally {
                    inFlight.remove(key)
                }
            }
        }
        return deferred.await()
    }

    private fun loadFromDiskOrNetwork(context: Context, url: String): ImageBitmap? {
        val dir = File(context.cacheDir, "avatars").apply { mkdirs() }
        val hash = hashKey(url)
        val file = File(dir, "$hash.img")

        val bytes = if (file.exists() && file.length() > 128) {
            runCatching { file.readBytes() }.getOrNull()
        } else {
            downloadBytes(url)?.also { data ->
                runCatching {
                    val tmp = File(dir, "$hash.tmp")
                    tmp.writeBytes(data)
                    if (!tmp.renameTo(file)) {
                        file.writeBytes(data)
                        tmp.delete()
                    }
                    if (diskWritesSincePrune.incrementAndGet() >= 25) {
                        diskWritesSincePrune.set(0)
                        pruneDiskCache(dir)
                    }
                }
            }
        } ?: return null

        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) {
            runCatching { file.delete() }
            return null
        }

        var sample = 1
        while (opts.outWidth / sample > 256 || opts.outHeight / sample > 256) {
            sample *= 2
        }
        val decoded = BitmapFactory.decodeByteArray(
            bytes,
            0,
            bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample }
        )?.asImageBitmap()

        if (decoded != null) {
            memCache.put(url, decoded)
        }
        return decoded
    }

    private fun downloadBytes(url: String): ByteArray? = runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 5500
            readTimeout = 5500
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", AppConstants.DESKTOP_CHROME_UA)
            setRequestProperty("Referer", "https://www.tiktok.com/")
        }
        try {
            if (conn.responseCode !in 200..299) return@runCatching null
            conn.inputStream.use { input ->
                val out = ByteArrayOutputStream(16 * 1024)
                val buf = ByteArray(8 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_IMAGE_BYTES) return@runCatching null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    private fun pruneDiskCache(dir: File) {
        val files = dir.listFiles() ?: return
        if (files.size <= MAX_DISK_FILES) return
        files.sortedBy { it.lastModified() }
            .take(files.size - MAX_DISK_FILES)
            .forEach { runCatching { it.delete() } }
    }

    private fun hashKey(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
        val chars = CharArray(24)
        val hex = "0123456789abcdef"
        for (i in 0 until 12) {
            val v = digest[i].toInt() and 0xFF
            chars[i * 2] = hex[v ushr 4]
            chars[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(chars)
    }
}

@Composable
fun TikTokAvatar(
    avatarUrl: String,
    fallbackLabel: String,
    isGroup: Boolean,
    shape: Shape,
    size: Dp,
    containerColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier,
    context: Context = LocalContext.current,
    fallbackContent: (@Composable () -> Unit)? = null
) {
    val cachedInitially = remember(avatarUrl) { AvatarCache.getMemory(avatarUrl) }
    var bitmap by remember(avatarUrl) { mutableStateOf(cachedInitially) }

    if (cachedInitially == null && avatarUrl.isNotBlank()) {
        LaunchedEffect(avatarUrl, context) {
            bitmap = AvatarCache.load(context, avatarUrl)
        }
    }

    Box(
        modifier = modifier
            .size(size)
            .clip(shape)
            .background(containerColor),
        contentAlignment = Alignment.Center
    ) {
        if (cachedInitially != null) {
            // Fast path: zero animation allocation when avatar is already cached in RAM
            Image(
                bitmap = cachedInitially,
                contentDescription = fallbackLabel,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else if (avatarUrl.isBlank()) {
            // Fast path: zero animation/derivedState/graphicsLayer allocation when no avatar URL exists
            AvatarFallbackContent(
                fallbackLabel = fallbackLabel,
                isGroup = isGroup,
                size = size,
                contentColor = contentColor,
                fallbackContent = fallbackContent
            )
        } else {
            val motion = MaterialTheme.motionScheme
            val imageAlphaState = animateFloatAsState(
                targetValue = if (bitmap != null) 1f else 0f,
                animationSpec = motion.defaultEffectsSpec(),
                label = "avatar_alpha"
            )
            // Only recompose once when crossing 0.99f instead of on every fade-in frame
            val showFallback by remember(imageAlphaState) {
                derivedStateOf { imageAlphaState.value < 0.99f }
            }
            if (bitmap == null || showFallback) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer { alpha = 1f - imageAlphaState.value },
                    contentAlignment = Alignment.Center
                ) {
                    AvatarFallbackContent(
                        fallbackLabel = fallbackLabel,
                        isGroup = isGroup,
                        size = size,
                        contentColor = contentColor,
                        fallbackContent = fallbackContent
                    )
                }
            }

            val img = bitmap
            if (img != null) {
                Image(
                    bitmap = img,
                    contentDescription = fallbackLabel,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer { alpha = imageAlphaState.value }
                )
            }
        }
    }
}

@Composable
private fun AvatarFallbackContent(
    fallbackLabel: String,
    isGroup: Boolean,
    size: Dp,
    contentColor: Color,
    fallbackContent: (@Composable () -> Unit)?
) {
    if (fallbackContent != null) {
        fallbackContent()
    } else if (isGroup) {
        Icon(
            imageVector = Icons.Rounded.Group,
            contentDescription = null,
            tint = contentColor,
            modifier = Modifier.size(size * 0.48f)
        )
    } else {
        val initial = fallbackLabel.firstOrNull()?.uppercaseChar()?.toString() ?: "?"
        Text(
            text = initial,
            style = MaterialTheme.typography.titleMediumEmphasized,
            color = contentColor
        )
    }
}
