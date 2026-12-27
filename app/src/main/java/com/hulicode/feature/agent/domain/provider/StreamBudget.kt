package com.hulicode.feature.agent.domain.provider

import com.hulicode.core.util.BoundedLineReader

/** 读一行 SSE；超长行直接中断（截断的 JSON 不能当完整事件解析）。流结束返回 null。 */
fun BoundedLineReader.readSseLine(): String? {
    val line = readLine() ?: return null
    if (line.truncated) {
        throw StreamApiException(
            code = "response_too_large",
            message = "上游返回内容异常（单行超过 ${MAX_SSE_LINE_CHARS / 1024 / 1024}MB），已中断"
        )
    }
    return line.text
}

/**
 * 单次流式响应允许累积的增量字符上限。
 *
 * 日志缓冲 `rawSse` 已有 512K 封顶，但**业务侧**的累积器（正文 / 思考 / 工具入参）此前没有任何上限：
 * provider 的 baseUrl 用户可自定义，异常或被劫持的上游可以无限下发 delta，客户端照单全收会撑爆堆。
 */
const val MAX_STREAM_CHARS = 4 * 1024 * 1024

/**
 * 单行 SSE 的字符上限。增量预算在解析出 delta 之后才计数，单行本身若无上限，
 * `readLine()` 会先把整行（可能数百 MB）拼进内存，预算根本来不及拦截。
 * 16M 足以容纳整块返回的生图 data URL，正常文本 delta 远小于此。
 */
const val MAX_SSE_LINE_CHARS = 16 * 1024 * 1024

/** 单次响应图片（base64 字符）总量上限；图片不走文本增量预算，必须单独封顶。 */
const val MAX_STREAM_IMAGE_CHARS = 48 * 1024 * 1024

/** 单次响应图片张数上限。 */
const val MAX_STREAM_IMAGES = 16

/**
 * 单次响应签名/加密思考快照（signature、redacted data、encrypted_content、
 * thoughtSignature）字符总量上限。此前签名不走任何预算：异常上游可用
 * signature_delta 无限下发，累积进内存并落库、每轮回传。
 */
const val MAX_STREAM_SIGNATURE_CHARS = 4 * 1024 * 1024

/**
 * 统计一次流式响应累积的增量字符数，超过 [maxChars] 即抛 [StreamApiException] 中断本次请求。
 *
 * 选择中断而非静默截断：工具入参被截断会变成半截 JSON 被当作参数执行，正文被截断会让用户拿到残缺回答，
 * 都不如直接报错。4M 字符比任何模型的正常输出高两个数量级，正常使用不会触发。
 */
class StreamBudget(
    private val maxChars: Int = MAX_STREAM_CHARS,
    private val maxImageChars: Int = MAX_STREAM_IMAGE_CHARS,
    private val maxImages: Int = MAX_STREAM_IMAGES,
    private val maxSignatureChars: Int = MAX_STREAM_SIGNATURE_CHARS
) {
    // 并发安全：累积器可能被 WS 读线程与主收集协程同时喂入，非原子计数会
    // 丢更新使预算形同虚设。全部计数在同一把锁内完成并校验。
    private val lock = Any()
    private var total = 0L
    private var imageTotal = 0L
    private var imageCount = 0
    private var signatureTotal = 0L

    fun add(delta: String) {
        if (delta.isEmpty()) return
        synchronized(lock) {
            total += delta.length
            if (total > maxChars) {
                throw StreamApiException(
                    code = "response_too_large",
                    message = "上游返回内容异常（单次响应超过 ${maxChars / 1024}KB），已中断"
                )
            }
        }
    }

    /**
     * 登记「完整值覆盖」型增量：同一槽位先以 delta 逐片到达、后以完整值
     * （args.done / output_item.done / 快照）重复到达时，只计超出已计长度的部分，
     * 避免同一份内容计两三遍把合法长参数误杀。调用方跟踪该槽位已计长度。
     */
    fun addGrowth(previousLength: Int, currentLength: Int) {
        if (currentLength > previousLength) {
            synchronized(lock) {
                total += (currentLength - previousLength)
                if (total > maxChars) {
                    throw StreamApiException(
                        code = "response_too_large",
                        message = "上游返回内容异常（单次响应超过 ${maxChars / 1024}KB），已中断"
                    )
                }
            }
        }
    }

    /** 签名槽位的完整值覆盖：只计增量部分（见 [addGrowth]）。 */
    fun addSignatureGrowth(previousLength: Int, currentLength: Int) {
        if (currentLength > previousLength) addSignature(currentLength - previousLength)
    }

    /** 已登记图片被完整值覆盖（如 added/done 重复到达）：只计字符增量，不重复计张数。 */
    fun addImageGrowth(previousChars: Int, currentChars: Int) {
        if (currentChars <= previousChars) return
        synchronized(lock) {
            imageTotal += (currentChars - previousChars)
            if (imageTotal > maxImageChars) {
                throw StreamApiException(
                    code = "response_too_large",
                    message = "上游返回图片异常（单次响应图片超过 $maxImages 张或 ${maxImageChars / 1024 / 1024}MB），已中断"
                )
            }
        }
    }

    /** 登记签名/加密快照字符；与正文分开计数，超限同样中断而非静默丢弃。 */
    fun addSignature(chars: Int) {
        if (chars <= 0) return
        synchronized(lock) {
            signatureTotal += chars
            if (signatureTotal > maxSignatureChars) {
                throw StreamApiException(
                    code = "response_too_large",
                    message = "上游返回签名异常（单次响应签名超过 ${maxSignatureChars / 1024}KB），已中断"
                )
            }
        }
    }

    fun addSignature(value: String?) = addSignature(value?.length ?: 0)

    /** 登记一张整块到达的图片（[base64Chars] 为其 base64 长度）；超限同样中断而非静默丢图。 */
    fun addImage(base64Chars: Int) {
        synchronized(lock) {
            imageCount++
            imageTotal += base64Chars.coerceAtLeast(0)
            if (imageCount > maxImages || imageTotal > maxImageChars) {
                throw StreamApiException(
                    code = "response_too_large",
                    message = "上游返回图片异常（单次响应图片超过 $maxImages 张或 ${maxImageChars / 1024 / 1024}MB），已中断"
                )
            }
        }
    }
}
