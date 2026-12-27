package com.muse.gomepc.player

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.ptr.PointerByReference

/**
 * libmpv C API 常量（client.h / render.h 对应）。
 * 只收录 Step 4 需要的子集。
 */
object MpvEventId {
    const val NONE = 0
    const val SHUTDOWN = 1
    const val LOG_MESSAGE = 2
    const val GET_PROPERTY_REPLY = 3
    const val SET_PROPERTY_REPLY = 4
    const val COMMAND_REPLY = 5
    const val START_FILE = 6
    const val END_FILE = 7
    const val FILE_LOADED = 8
    const val TRACKS_CHANGED = 9
    const val TRACK_SWITCHED = 10
    const val IDLE = 11
    const val PAUSE = 12
    const val UNPAUSE = 13
    const val TICK = 14
    const val SCRIPT_INPUT_DISPATCH = 15
    const val CLIENT_MESSAGE = 16
    const val VIDEO_RECONFIG = 17
    const val AUDIO_RECONFIG = 18
    const val METADATA_UPDATE = 19
    const val SEEK = 20
    const val PLAYBACK_RESTART = 21
    const val PROPERTY_CHANGE = 22
    const val CHAPTER_CHANGE = 23
    const val QUEUE_OVERFLOW = 24
    const val HOOK = 25
}

/** mpv_event_end_file.reason（client.h：MPV_END_FILE_REASON_*）。 */
object MpvEndFileReason {
    const val EOF = 0
    const val STOP = 1
    const val QUIT = 2
    const val ERROR = 3
}

object MpvFormat {
    const val NONE = 0
    const val STRING = 1
    const val OSD_STRING = 2
    const val FLAG = 3
    const val INT64 = 4
    const val DOUBLE = 5
    const val NODE = 6
    const val NODE_ARRAY = 7
    const val NODE_MAP = 8
    const val BYTE_ARRAY = 9
}

/** struct mpv_event { int event_id; int error; uint64_t reply_userdata; void *data; } */
open class MpvEvent(p: Pointer?) : Structure(p) {
    @JvmField var event_id: Int = 0
    @JvmField var error: Int = 0
    @JvmField var reply_userdata: Long = 0
    @JvmField var data: Pointer? = null
    override fun getFieldOrder(): List<String> =
        listOf("event_id", "error", "reply_userdata", "data")
}

/** struct mpv_event_property { const char *name; mpv_format format; void *data; } */
open class MpvEventProperty(p: Pointer?) : Structure(p) {
    @JvmField var name: String? = null
    @JvmField var format: Int = 0
    @JvmField var data: Pointer? = null
    override fun getFieldOrder(): List<String> =
        listOf("name", "format", "data")
}

/** struct mpv_event_log_message { const char *prefix; const char *level; const char *text; } */
open class MpvEventLogMessage(p: Pointer?) : Structure(p) {
    @JvmField var prefix: String? = null
    @JvmField var level: String? = null
    @JvmField var text: String? = null
    override fun getFieldOrder(): List<String> =
        listOf("prefix", "level", "text")
}

/** struct mpv_event_end_file { int reason; int error; }（reason 见 MpvEndFileReason） */
open class MpvEventEndFile(p: Pointer?) : Structure(p) {
    @JvmField var reason: Int = 0
    @JvmField var error: Int = 0
    override fun getFieldOrder(): List<String> =
        listOf("reason", "error")
}

/** mpv/render.h 参数类型（mpv_render_param_type）。 */
object MpvRenderParamType {
    const val INVALID = 0
    const val API_TYPE = 1
    const val OPENGL_INIT_PARAMS = 2
    const val OPENGL_FBO = 3
    const val FLIP_Y = 4
    const val DEPTH = 5
    const val ICC_PROFILE = 6
    const val AMBIENT_LIGHT = 7
    const val X11_DISPLAY = 8
    const val WL_DISPLAY = 9
    const val ADVANCED_CONTROL = 10
    const val NEXT_FRAME_INFO = 11
    const val BLOCK_FOR_TARGET_TIME = 12
    const val SKIP_RENDERING = 13
    const val D3D11_INIT_PARAMS = 21
    const val D3D11_FBO = 22
    /** client API 2.7+：选择 "gpu-next" / "gpu" renderer（旧版 render API 只有 gpu）。 */
    const val RENDERER = 23
}

/** mpv_render_frame_info.flags。 */
object MpvRenderFrameInfoFlag {
    const val PRESENT = 1
    const val REDRAW = 2
    const val REPEAT = 4
    const val BLOCK_VSYNC = 8
}

/** MPV_RENDER_UPDATE_FRAME（mpv_render_context_update 返回值位）。 */
object MpvRenderUpdateFlag {
    const val FRAME = 1L
}

/**
 * struct mpv_render_frame_info { uint64_t flags; int64_t target_time; }
 * target_time 为 mpv_get_time_us() 同一时钟下的目标显示时刻（微秒）。
 */
open class MpvRenderFrameInfo(p: Pointer?) : Structure(p) {
    @JvmField var flags: Long = 0
    @JvmField var target_time: Long = 0
    override fun getFieldOrder(): List<String> = listOf("flags", "target_time")
}

/**
 * mpv_render_context_set_update_callback 的回调。
 * 警告（render.h）：回调可能在任意线程触发，回调内禁止调用任何 mpv API，
 * 只能发信号唤醒渲染线程。
 */
interface MpvRenderUpdateCallback : Callback {
    fun invoke(cbCtx: Pointer?)
}

/**
 * libmpv JNA 绑定（手写，vlcj 模式，不依赖 vlcj 库）。
 * 函数签名对照 mpv/client.h 与 mpv/render.h。
 */
interface LibMpv : Library {

    /** 失败返回 NULL（JNA 映射为 null 或 Pointer.NULL，调用方两者都要判）。 */
    fun mpv_create(): Pointer?
    fun mpv_initialize(ctx: Pointer): Int
    fun mpv_terminate_destroy(ctx: Pointer)

    fun mpv_set_option_string(ctx: Pointer, name: String, data: String): Int

    /** args 必须 NULL 结尾：arrayOf("loadfile", url, "replace", null) */
    fun mpv_command(ctx: Pointer, args: Array<String?>): Int
    fun mpv_command_string(ctx: Pointer, args: String): Int

    /**
     * mpv_command_node(ctx, args, result)：args/result 均为 mpv_node*（裸内存）。
     * mpv_node 布局（x64）：union 8 字节 @0，format int @8，总 16 字节。
     * result 用完必须 mpv_free_node_contents 释放。screenshot-raw 取帧用。
     */
    fun mpv_command_node(ctx: Pointer, args: Pointer, result: Pointer): Int

    /** 释放 mpv_command_node / mpv_get_property(NODE) 填充的 node 内容。 */
    fun mpv_free_node_contents(node: Pointer)

    fun mpv_set_property_string(ctx: Pointer, name: String, data: String): Int

    /** 返回 char*，用完必须 mpv_free；失败返回 NULL */
    fun mpv_get_property_string(ctx: Pointer, name: String): Pointer?

    /** data 为调用方分配的内存（如 Memory(8)），按 format 写入 */
    fun mpv_get_property(ctx: Pointer, name: String, format: Int, data: Pointer): Int

    fun mpv_observe_property(ctx: Pointer, reply_userdata: Long, name: String, format: Int): Int
    fun mpv_unobserve_property(ctx: Pointer, registered_reply_userdata: Long): Int

    /** 返回 &mpv_event（mpv 拥有的静态内存，不要 free）；超时返回 event_id=NONE；失败返回 NULL */
    fun mpv_wait_event(ctx: Pointer, timeout: Double): Pointer?

    fun mpv_free(ptr: Pointer)

    /**
     * 返回 mpv 错误码对应的英文描述（C 返回 UTF-8 字符串；JNA 按默认字符集解码，
     * JDK 18+ 默认 UTF-8）。C 可能返回 NULL，此时 JNA 映射为 null，调用方要判空。
     */
    fun mpv_error_string(error: Int): String?

    /** 启用日志消息事件（minLevel: "info"/"warn"/"error" 等） */
    fun mpv_request_log_messages(ctx: Pointer, minLevel: String): Int

    // ---- render API（render.h）----

    /**
     * client API 版本，编码为 (major << 16) | minor。
     * C 返回 unsigned long：Windows x64 下 unsigned long 是 32 位，故 JNA 用 Int 接，
     * 不能用 Long（高 32 位寄存器内容未定义）。
     */
    fun mpv_client_api_version(): Int

    /** mpv 内部时钟（微秒），与 mpv_render_frame_info.target_time 同一时钟。 */
    fun mpv_get_time_us(ctx: Pointer): Long

    /**
     * 创建 render context。params 为 mpv_render_param 数组的裸内存
     * （每项 16 字节：int type + 填充 + void* data），以 INVALID 项结尾。
     * 失败返回负错误码；成功时 ctxOut 写入 mpv_render_context*。
     */
    fun mpv_render_context_create(ctxOut: PointerByReference, mpv: Pointer, params: Pointer): Int

    /** 释放 render context。必须在 mpv_terminate_destroy 之前、且无 render 在途时调用。 */
    fun mpv_render_context_free(ctx: Pointer)

    /** 查询是否有新帧待渲染（返回 MPV_RENDER_UPDATE_* 位掩码）。只能在渲染线程调用。 */
    fun mpv_render_context_update(ctx: Pointer): Long

    /** 渲染一帧到 params 指定的目标（D3D11_FBO 等）。只能在渲染线程调用。 */
    fun mpv_render_context_render(ctx: Pointer, params: Pointer): Int

    /** Present 完成后通知 mpv（释放 vo_libmpv 的 flip_page 等待）。 */
    fun mpv_render_context_report_swap(ctx: Pointer)

    /** 设置新帧通知回调（传 null 解除）。回调内禁止调用 mpv API。 */
    fun mpv_render_context_set_update_callback(ctx: Pointer, callback: MpvRenderUpdateCallback?, cbCtx: Pointer?)

    /** 读取单个 render 参数（如 NEXT_FRAME_INFO）。param 为单个 mpv_render_param 的裸内存。 */
    fun mpv_render_context_get_info(ctx: Pointer, param: Pointer): Int

    companion object {
        val INSTANCE: LibMpv by lazy {
            val os = System.getProperty("os.name", "").lowercase()
            val isWindows = os.contains("win")
            val isMac = os.contains("mac") || os.contains("darwin")
            // 按操作系统区分库文件名：Windows libmpv-2.dll / Linux libmpv.so.2 / libmpv.so / macOS libmpv.2.dylib
            val bundledNames: List<String> = when {
                isWindows -> listOf("libmpv-2.dll")
                isMac -> listOf("libmpv.2.dylib", "libmpv.dylib")
                else -> listOf("libmpv.so.2", "libmpv.so")
            }
            val systemNames: List<String> = when {
                isWindows -> listOf("libmpv-2", "mpv")
                isMac -> listOf("libmpv.2", "libmpv", "mpv")
                else -> listOf("libmpv.so.2", "libmpv.so", "libmpv", "mpv")
            }

            // 1. 优先用绝对路径加载 app 目录 / JAR 所在目录 / 工作目录下的打包库（最可靠）
            val dirs = ArrayList<java.io.File>()
            try {
                // 从当前 JAR 位置推导 app 目录（jpackage: app/xxx.jar → 上级即 app 根目录的父级）
                val jarUrl = LibMpv::class.java.protectionDomain?.codeSource?.location
                if (jarUrl != null) {
                    val jarPath = java.io.File(jarUrl.toURI())
                    // jar 在 app/ 下，DLL 在 app/ 的上级目录（Gome/ 根目录），也可能就在 app/ 下
                    jarPath.parentFile?.let { dirs.add(it) }
                    jarPath.parentFile?.parentFile?.let { dirs.add(it) }
                }
            } catch (_: Throwable) { }
            try {
                dirs.add(java.io.File(System.getProperty("user.dir", ".")))
            } catch (_: Throwable) { }
            for (dir in dirs.distinct()) {
                for (name in bundledNames) {
                    val file = java.io.File(dir, name)
                    if (file.isFile) {
                        try {
                            return@lazy Native.load(file.absolutePath, LibMpv::class.java) as LibMpv
                        } catch (_: Throwable) { }
                    }
                }
            }
            // 2. 回退：按库名搜索（系统库路径）
            var lastError: Throwable? = null
            for (name in systemNames) {
                try {
                    return@lazy Native.load(name, LibMpv::class.java) as LibMpv
                } catch (e: Throwable) {
                    lastError = e
                }
            }
            throw IllegalStateException(
                "无法加载 libmpv，已尝试库名: ${systemNames.joinToString()}，" +
                    "请确认已安装 libmpv（Windows: libmpv-2.dll / Linux: libmpv.so.2 / macOS: libmpv.2.dylib）",
                lastError
            )
        }
    }
}
