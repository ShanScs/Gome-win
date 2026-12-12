package com.muse.gomepc.danmaku

import com.muse.gomepc.player.DebugLog
import com.muse.gomepc.player.LibMpv
import com.muse.gomepc.player.MpvPlayer
import com.muse.gomepc.player.MpvRenderFrameInfoFlag
import com.muse.gomepc.player.MpvRenderParamType
import com.muse.gomepc.player.MpvRenderUpdateCallback
import com.muse.gomepc.player.MpvRenderUpdateFlag
import com.muse.gomepc.player.Win32Util
import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary
import java.awt.Canvas
import java.awt.Font
import java.awt.FontMetrics
import java.awt.image.BufferedImage
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * GPU 弹幕层（Windows）：跟随 mpv 的做法——视频帧与弹幕在同一 GPU 上下文里
 * 合成一帧再 Present，与 vsync 对齐，像 mpv 渲染字幕/OSD 那样。
 *
 * 路径：libmpv render API（D3D11 backend + gpu-next renderer）把视频帧
 * （含 mpv 字幕/OSD、HDR tone mapping）渲染到离屏纹理；弹幕整条位图
 * （文字+描边+颜色+小黄脸图片表情+Unicode emoji，后台光栅化）上传为
 * D3D11 纹理，渲染线程每 vsync 把视频纹理 + 弹幕纹理四边形合成到
 * flip-model swapchain 后 Present(1)。没有独立透明覆盖窗，没有每帧
 * 整面 CPU 表面推送/上传；只有新弹幕位图首次上传是小块上传。
 *
 * 视频帧只在 mpv 给出新帧且到达 target_time 时才重渲染到离屏纹理，
 * 弹幕在两帧视频之间以显示刷新率重合成（24/30fps 视频下弹幕仍 60fps），
 * 且不重复跑 gpu-next 全帧渲染（省功耗/风扇）。
 *
 * 前提：libmpv client API >= 2.7（render API 可选 gpu-next renderer）。
 * 旧版 render API 只有旧 gpu renderer（HDR/DV 画质回退），版本不够时
 * attach 直接失败，由调用方回退 wid + AWT 覆盖层，绝不静默降画质。
 *
 * 线程模型：全部 GPU 对象只在渲染线程访问；mpv update callback 只发信号，
 * 不调用 mpv API；engine.step 在渲染线程执行（与 AWT 面板 tick 同理，
 * 引擎池/在屏列表本身是线程安全的）。
 */
class GpuDanmakuRenderer(
    private val engine: DanmakuEngine,
    private val canvasProvider: () -> Canvas?,
    private val timePosProvider: () -> Double,
    private val isPausedProvider: () -> Boolean
) : MpvPlayer.RenderHost {

    // ---------- COM 基础 ----------

    /** COM 接口指针 + vtable 调用。所有方法只在渲染线程（或 attach 线程）调用。 */
    private class ComPtr(val ptr: Pointer) {
        private fun fn(index: Int): Function {
            val vtable = ptr.getPointer(0)
            return Function.getFunction(vtable.getPointer(index * 8L))
        }
        fun callInt(index: Int, vararg args: Any?): Int =
            fn(index).invokeInt(arrayOf<Any?>(ptr, *args))
        fun callVoid(index: Int, vararg args: Any?) {
            fn(index).invokeVoid(arrayOf<Any?>(ptr, *args))
        }
        fun callPtr(index: Int, vararg args: Any?): Pointer? =
            fn(index).invokePointer(arrayOf<Any?>(ptr, *args))
        fun callLong(index: Int, vararg args: Any?): Long =
            fn(index).invokeLong(arrayOf<Any?>(ptr, *args))
        fun release() {
            try { callInt(2) } catch (_: Throwable) { }
        }
        fun queryInterface(iid: Memory): ComPtr? {
            val out = PointerByReference()
            val hr = callInt(0, iid, out)
            if (hr < 0) return null
            val p = out.value ?: return null
            if (p == Pointer.NULL) return null
            return ComPtr(p)
        }
    }

    private fun guidMemory(uuid: String): Memory {
        val u = UUID.fromString(uuid)
        val m = Memory(16)
        val msb = u.mostSignificantBits
        val lsb = u.leastSignificantBits
        m.setInt(0, (msb ushr 32).toInt())
        m.setShort(4, (msb ushr 16).toShort())
        m.setShort(6, msb.toShort())
        for (i in 0 until 8) {
            m.setByte(8L + i, (lsb ushr (56 - i * 8)).toByte())
        }
        return m
    }

    private fun checkHr(hr: Int, what: String) {
        if (hr < 0) throw IllegalStateException("$what 失败 HRESULT=0x${hr.toUInt().toString(16)}")
    }

    // ---------- 系统库 ----------

    private interface D3D11Lib : StdCallLibrary {
        fun D3D11CreateDevice(
            adapter: Pointer?, driverType: Int, software: Pointer?, flags: Int,
            featureLevels: Pointer?, numFeatureLevels: Int, sdkVersion: Int,
            deviceOut: PointerByReference, featureLevelOut: Pointer?,
            contextOut: PointerByReference
        ): Int
    }

    private interface D3DCompilerLib : StdCallLibrary {
        fun D3DCompile(
            srcData: Pointer, srcSize: Long, sourceName: String?,
            defines: Pointer?, include: Pointer?, entryPoint: String,
            target: String, flags1: Int, flags2: Int,
            codeOut: PointerByReference, errorOut: PointerByReference
        ): Int
    }

    private interface Kernel32Lib : StdCallLibrary {
        fun WaitForSingleObject(handle: Pointer, milliseconds: Int): Int
        fun CloseHandle(handle: Pointer): Boolean
    }

    private interface User32Lib : StdCallLibrary {
        fun GetClientRect(hwnd: Pointer, rect: Pointer): Boolean
    }

    // ---------- 状态 ----------

    @Volatile private var running = false
    @Volatile private var mpvPtr: Pointer? = null
    @Volatile private var renderCtx: Pointer? = null
    private var renderThread: Thread? = null
    private val wakeLock = Object()
    private val detachLock = Any()
    private val detached = AtomicBoolean(true)

    // D3D 对象（渲染线程独占；attach 线程创建后交棒给渲染线程）
    private var device: ComPtr? = null
    private var context: ComPtr? = null
    private var swapChain: ComPtr? = null
    private var frameLatencyHandle: Pointer? = null
    private var backBuffer: ComPtr? = null
    private var backBufferRtv: ComPtr? = null
    private var offscreenTex: ComPtr? = null
    private var offscreenSrv: ComPtr? = null
    private var vertexShader: ComPtr? = null
    private var pixelShader: ComPtr? = null
    private var inputLayout: ComPtr? = null
    private var blendOpaque: ComPtr? = null
    private var blendAlpha: ComPtr? = null
    private var rasterizerState: ComPtr? = null
    private var samplerState: ComPtr? = null
    private var vertexBuffer: ComPtr? = null
    private var constantBuffer: ComPtr? = null

    private var currentHwnd: Long = 0
    private var lastCanvas: Canvas? = null
    private var swapWidth = 0
    private var swapHeight = 0
    @Volatile private var clientWidth = 0
    @Volatile private var clientHeight = 0
    @Volatile private var devScale = 1f
    private var logicalWidth = 0f
    private var logicalHeight = 0f
    private var offscreenValid = false
    private var videoDirty = true
    private var pendingSwapReport = false
    private var featureLevel = 0

    private val bitmapCache = DanmakuBitmapCache()

    private class GpuTexture(val tex: ComPtr, val srv: ComPtr, val width: Int, val height: Int) {
        var lastUseFrame: Long = 0
    }

    private data class DrawItem(val tex: GpuTexture, val x: Float, val y: Float)
    private val textures = LinkedHashMap<String, GpuTexture>(128, 0.75f, true)
    private var frameCounter = 0L
    private var uploadsThisFrame = 0

    // 渲染线程字体度量（与光栅化同字体同字号）
    private var metricsFontSize = -1
    private var metricsFont: Font? = null
    private var fontMetrics: FontMetrics? = null
    private var fontAscent = 0

    // mpv update callback：只发信号，禁止调用 mpv API（render.h 要求）。
    // 必须持有强引用防 GC（JNA 回调被回收后 native 调用会崩）。
    private val updateCallback = object : MpvRenderUpdateCallback {
        override fun invoke(cbCtx: Pointer?) {
            signalWake()
        }
    }

    private fun signalWake() {
        synchronized(wakeLock) { wakeLock.notifyAll() }
    }

    private fun waitWake(timeoutMs: Long) {
        if (timeoutMs <= 0) return
        synchronized(wakeLock) {
            try { wakeLock.wait(timeoutMs) } catch (_: InterruptedException) { }
        }
    }

    // ---------- RenderHost ----------

    override fun attach(mpv: Pointer): String? {
        return try {
            val lib = LibMpv.INSTANCE
            val version = lib.mpv_client_api_version()
            val major = version ushr 16
            val minor = version and 0xFFFF
            DebugLog.d("Danmaku", "GPU 弹幕层尝试启动：libmpv client API $major.$minor")
            if (major < 2 || (major == 2 && minor < 7)) {
                // 2.7 之前 render API 只有旧 gpu renderer，没有 gpu-next：
                // HDR tone mapping / DV 会回退，违反画质铁律，直接放弃走 wid 回退。
                return "libmpv client API $major.$minor < 2.7，render API 无 gpu-next renderer"
            }
            val canvas = canvasProvider() ?: return "视频画布不存在"
            if (!canvas.isDisplayable) return "视频画布未就绪（not displayable）"
            val hwnd = Win32Util.hwnd(canvas)
            if (hwnd == 0L) return "视频画布 HWND 无效"
            mpvPtr = mpv
            createDeviceAndSwapChain(hwnd)
            createPipelineObjects()
            createOffscreen(swapWidth, swapHeight)
            createRenderContext()
            detached.set(false)
            running = true
            renderThread = Thread({ renderLoop() }, "gome-gpu-danmaku").apply {
                isDaemon = true
                start()
            }
            DebugLog.d(
                "Danmaku",
                "弹幕渲染路径：GPU libmpv D3D11 render API (gpu-next)，" +
                    "swapchain=${swapWidth}x$swapHeight R8G8B8A8_UNORM flip-discard，featureLevel=0x${featureLevel.toString(16)}"
            )
            null
        } catch (e: Throwable) {
            DebugLog.d("Danmaku", "GPU 弹幕层启动失败：${e.message}")
            cleanupAll()
            e.message ?: "GPU 初始化失败"
        }
    }

    override fun detach(): Boolean {
        synchronized(detachLock) {
            if (detached.get() && renderThread == null) return true
            running = false
            signalWake()
            val th = renderThread
            if (th != null && th !== Thread.currentThread()) {
                try { th.join(3000) } catch (_: Throwable) { }
                if (th.isAlive) {
                    DebugLog.d("Danmaku", "GPU 渲染线程 3 秒未停下，暂不释放 render context（防 use-after-free）")
                    return false
                }
            }
            renderThread = null
            cleanupAll()
            detached.set(true)
            DebugLog.d("Danmaku", "GPU 弹幕层已停止并释放")
            return true
        }
    }

    /** 释放 render context 与全部 D3D 资源（渲染线程已停或尚未启动时调用）。 */
    private fun cleanupAll() {
        val lib = try { LibMpv.INSTANCE } catch (_: Throwable) { null }
        val ctx = renderCtx
        renderCtx = null
        if (lib != null && ctx != null && ctx != Pointer.NULL) {
            try { lib.mpv_render_context_set_update_callback(ctx, null, null) } catch (_: Throwable) { }
            if (pendingSwapReport) {
                try { lib.mpv_render_context_report_swap(ctx) } catch (_: Throwable) { }
                pendingSwapReport = false
            }
            try { lib.mpv_render_context_free(ctx) } catch (_: Throwable) { }
        }
        releaseD3D()
        try { bitmapCache.close() } catch (_: Throwable) { }
        mpvPtr = null
        offscreenValid = false
        videoDirty = true
    }

    private fun releaseD3D() {
        for ((_, t) in textures) {
            t.srv.release(); t.tex.release()
        }
        textures.clear()
        offscreenSrv?.release(); offscreenSrv = null
        offscreenTex?.release(); offscreenTex = null
        backBufferRtv?.release(); backBufferRtv = null
        backBuffer?.release(); backBuffer = null
        frameLatencyHandle?.let { h ->
            try { kernel32().CloseHandle(h) } catch (_: Throwable) { }
        }
        frameLatencyHandle = null
        swapChain?.release(); swapChain = null
        vertexBuffer?.release(); vertexBuffer = null
        constantBuffer?.release(); constantBuffer = null
        blendOpaque?.release(); blendOpaque = null
        blendAlpha?.release(); blendAlpha = null
        rasterizerState?.release(); rasterizerState = null
        samplerState?.release(); samplerState = null
        inputLayout?.release(); inputLayout = null
        vertexShader?.release(); vertexShader = null
        pixelShader?.release(); pixelShader = null
        context?.release(); context = null
        device?.release(); device = null
        currentHwnd = 0
        swapWidth = 0
        swapHeight = 0
    }

    // ---------- D3D 创建 ----------

    private val kernel32Lib: Kernel32Lib by lazy {
        com.sun.jna.Native.load("kernel32", Kernel32Lib::class.java) as Kernel32Lib
    }
    private val user32Lib: User32Lib by lazy {
        com.sun.jna.Native.load("user32", User32Lib::class.java) as User32Lib
    }

    private fun kernel32(): Kernel32Lib = kernel32Lib

    private fun user32(): User32Lib = user32Lib

    private fun clientRect(hwnd: Long): Pair<Int, Int>? {
        val rect = Memory(16)
        val ok = try {
            user32().GetClientRect(Pointer.createConstant(hwnd), rect)
        } catch (_: Throwable) {
            false
        }
        if (!ok) return null
        val w = rect.getInt(8) - rect.getInt(0)
        val h = rect.getInt(12) - rect.getInt(4)
        if (w <= 0 || h <= 0) return null
        return w to h
    }

    private fun createDeviceAndSwapChain(hwnd: Long) {
        val d3d11 = com.sun.jna.Native.load("d3d11", D3D11Lib::class.java) as D3D11Lib
        // BGRA_SUPPORT(0x20) + VIDEO_SUPPORT(0x800，d3d11va 硬解在同一 device 上解码必需）
        val flags = 0x20 or 0x800
        val levels = Memory(12)
        levels.setInt(0, 0xB100) // 11.1
        levels.setInt(4, 0xB000) // 11.0
        levels.setInt(8, 0xA100) // 10.1
        val deviceOut = PointerByReference()
        val contextOut = PointerByReference()
        val levelOut = Memory(4)
        val hr = d3d11.D3D11CreateDevice(
            null, 1 /* HARDWARE */, null, flags, levels, 3, 7 /* SDK_VERSION */,
            deviceOut, levelOut, contextOut
        )
        checkHr(hr, "D3D11CreateDevice")
        val devPtr = deviceOut.value ?: throw IllegalStateException("D3D11CreateDevice 返回空 device")
        val ctxPtr = contextOut.value ?: throw IllegalStateException("D3D11CreateDevice 返回空 context")
        device = ComPtr(devPtr)
        context = ComPtr(ctxPtr)
        featureLevel = levelOut.getInt(0)
        createSwapChain(hwnd)
    }

    private fun createSwapChain(hwnd: Long) {
        val dev = device ?: throw IllegalStateException("device 不存在")
        val (w, h) = clientRect(hwnd) ?: throw IllegalStateException("取不到画布客户区尺寸")
        // device -> IDXGIDevice -> IDXGIAdapter -> IDXGIFactory2
        val dxgiDevice = dev.queryInterface(guidMemory("54ec77fa-1377-44e6-8c32-88fd5f44c84c"))
            ?: throw IllegalStateException("QueryInterface IDXGIDevice 失败")
        var adapter: ComPtr? = null
        var factory: ComPtr? = null
        try {
            val adapterOut = PointerByReference()
            checkHr(dxgiDevice.callInt(7, adapterOut), "IDXGIDevice::GetAdapter")
            adapter = ComPtr(adapterOut.value ?: throw IllegalStateException("GetAdapter 返回空"))
            val factoryOut = PointerByReference()
            checkHr(
                adapter.callInt(6, guidMemory("50c83a1c-e072-4c48-87b0-3630fa36a6d0"), factoryOut),
                "IDXGIAdapter::GetParent(IDXGIFactory2)"
            )
            factory = ComPtr(factoryOut.value ?: throw IllegalStateException("GetParent 返回空"))

            // DXGI_SWAP_CHAIN_DESC1（48 字节，12 个 int）
            val desc = Memory(48)
            desc.clear()
            desc.setInt(0, w)          // Width
            desc.setInt(4, h)          // Height
            desc.setInt(8, 28)         // Format = R8G8B8A8_UNORM
            desc.setInt(12, 0)         // Stereo
            desc.setInt(16, 1)         // SampleDesc.Count
            desc.setInt(20, 0)         // SampleDesc.Quality
            // BufferUsage: RENDER_TARGET_OUTPUT(0x20) | SHADER_INPUT(0x10) | UNORDERED_ACCESS(0x400)
            // UAV 是 libplacebo 把目标纹理标为 blit_dst 的前提（FL11+），缺了 gpu-next 渲染会失败。
            desc.setInt(24, 0x20 or 0x10 or 0x400)
            desc.setInt(28, 2)         // BufferCount
            desc.setInt(32, 0)         // Scaling = STRETCH
            desc.setInt(36, 4)         // SwapEffect = FLIP_DISCARD
            desc.setInt(40, 3)         // AlphaMode = IGNORE
            desc.setInt(44, 0x40)      // Flags = FRAME_LATENCY_WAITABLE_OBJECT
            val swapOut = PointerByReference()
            checkHr(
                factory.callInt(
                    15, dev.ptr, Pointer.createConstant(hwnd), desc,
                    Pointer.NULL, Pointer.NULL, swapOut
                ),
                "CreateSwapChainForHwnd"
            )
            val swap1 = ComPtr(swapOut.value ?: throw IllegalStateException("CreateSwapChainForHwnd 返回空"))
            val swap2 = swap1.queryInterface(guidMemory("a8be2ac4-199f-4946-b331-79599fb98de7"))
            swap1.release()
            swapChain = swap2 ?: throw IllegalStateException("QueryInterface IDXGISwapChain2 失败")
            // 禁止 DXGI 的 Alt+Enter 全屏切换（全屏由 App 自己管）：IDXGIFactory::MakeWindowAssociation=8
            try { factory.callInt(8, Pointer.createConstant(hwnd), 2 /* DXGI_MWA_NO_ALT_ENTER */) } catch (_: Throwable) { }
        } finally {
            factory?.release()
            adapter?.release()
            dxgiDevice.release()
        }
        currentHwnd = hwnd
        swapWidth = w
        swapHeight = h
        clientWidth = w
        clientHeight = h
        // 帧延迟 1 + waitable object：渲染线程等它与 vsync 对齐
        try { swapChain?.callInt(31, 1) } catch (_: Throwable) { }
        frameLatencyHandle = try { swapChain?.callPtr(33) } catch (_: Throwable) { null }
        createBackBufferViews()
    }

    private fun createBackBufferViews() {
        val swap = swapChain ?: throw IllegalStateException("swapchain 不存在")
        val dev = device ?: throw IllegalStateException("device 不存在")
        val bufOut = PointerByReference()
        checkHr(
            swap.callInt(9, 0, guidMemory("6f15aaf2-d208-4e89-9ab4-489535d34f9c"), bufOut),
            "IDXGISwapChain::GetBuffer"
        )
        backBuffer = ComPtr(bufOut.value ?: throw IllegalStateException("GetBuffer 返回空"))
        val rtvOut = PointerByReference()
        checkHr(dev.callInt(9, backBuffer!!.ptr, Pointer.NULL, rtvOut), "CreateRenderTargetView(backbuffer)")
        backBufferRtv = ComPtr(rtvOut.value ?: throw IllegalStateException("CreateRenderTargetView 返回空"))
    }

    /** 离屏视频纹理：mpv 渲染目标（RTV+SRV+UAV），合成时作为纹理采样。 */
    private fun createOffscreen(w: Int, h: Int) {
        val dev = device ?: throw IllegalStateException("device 不存在")
        offscreenSrv?.release(); offscreenSrv = null
        offscreenTex?.release(); offscreenTex = null
        // D3D11_TEXTURE2D_DESC（44 字节，11 个 int）
        val desc = Memory(44)
        desc.clear()
        desc.setInt(0, w)
        desc.setInt(4, h)
        desc.setInt(8, 1)      // MipLevels
        desc.setInt(12, 1)     // ArraySize
        desc.setInt(16, 28)    // R8G8B8A8_UNORM
        desc.setInt(20, 1)     // SampleDesc.Count
        desc.setInt(24, 0)     // SampleDesc.Quality
        desc.setInt(28, 0)     // Usage = DEFAULT
        desc.setInt(32, 0x20 or 0x8 or 0x80) // BindFlags = RTV | SRV | UAV
        desc.setInt(36, 0)     // CPUAccessFlags
        desc.setInt(40, 0)     // MiscFlags
        val texOut = PointerByReference()
        checkHr(dev.callInt(5, desc, Pointer.NULL, texOut), "CreateTexture2D(offscreen)")
        offscreenTex = ComPtr(texOut.value ?: throw IllegalStateException("CreateTexture2D 返回空"))
        val srvOut = PointerByReference()
        checkHr(dev.callInt(7, offscreenTex!!.ptr, Pointer.NULL, srvOut), "CreateShaderResourceView(offscreen)")
        offscreenSrv = ComPtr(srvOut.value ?: throw IllegalStateException("CreateShaderResourceView 返回空"))
        offscreenValid = false
        videoDirty = true
    }

    private fun compileShader(entry: String, target: String): ComPtr {
        val compiler = com.sun.jna.Native.load("d3dcompiler_47", D3DCompilerLib::class.java) as D3DCompilerLib
        val srcBytes = SHADER_SRC.toByteArray(Charsets.UTF_8)
        val src = Memory(srcBytes.size.toLong())
        src.write(0, srcBytes, 0, srcBytes.size)
        val codeOut = PointerByReference()
        val errOut = PointerByReference()
        val hr = compiler.D3DCompile(
            src, srcBytes.size.toLong(), null, null, null,
            entry, target, 0, 0, codeOut, errOut
        )
        if (hr < 0) {
            var msg = "D3DCompile($entry) 失败 HRESULT=0x${hr.toUInt().toString(16)}"
            val errPtr = errOut.value
            if (errPtr != null && errPtr != Pointer.NULL) {
                try {
                    val blob = ComPtr(errPtr)
                    val p = blob.callPtr(3)
                    if (p != null) msg += ": " + p.getString(0, "UTF-8").take(300)
                    blob.release()
                } catch (_: Throwable) { }
            }
            throw IllegalStateException(msg)
        }
        val blobPtr = codeOut.value ?: throw IllegalStateException("D3DCompile 返回空")
        return ComPtr(blobPtr)
    }

    private fun createPipelineObjects() {
        val dev = device ?: throw IllegalStateException("device 不存在")
        val vsBlob = compileShader("VSMain", "vs_4_0")
        val psBlob = compileShader("PSMain", "ps_4_0")
        try {
            val vsOut = PointerByReference()
            checkHr(
                dev.callInt(12, vsBlob.callPtr(3), vsBlob.callLong(4), Pointer.NULL, vsOut),
                "CreateVertexShader"
            )
            vertexShader = ComPtr(vsOut.value ?: throw IllegalStateException("CreateVertexShader 返回空"))
            val psOut = PointerByReference()
            checkHr(
                dev.callInt(15, psBlob.callPtr(3), psBlob.callLong(4), Pointer.NULL, psOut),
                "CreatePixelShader"
            )
            pixelShader = ComPtr(psOut.value ?: throw IllegalStateException("CreatePixelShader 返回空"))

            // 输入布局：POSITION float2 @0, TEXCOORD float2 @8
            fun semantic(name: String): Memory {
                val b = name.toByteArray(Charsets.UTF_8)
                val m = Memory((b.size + 1).toLong())
                m.clear()
                m.write(0, b, 0, b.size)
                return m
            }
            val posName = semantic("POSITION")
            val uvName = semantic("TEXCOORD")
            val elems = Memory(64)
            elems.clear()
            elems.setPointer(0, posName)
            elems.setInt(8, 0)    // SemanticIndex
            elems.setInt(12, 16)  // Format = R32G32_FLOAT
            elems.setInt(16, 0)   // InputSlot
            elems.setInt(20, 0)   // AlignedByteOffset
            elems.setInt(24, 0)   // InputSlotClass = PER_VERTEX
            elems.setInt(28, 0)   // InstanceDataStepRate
            elems.setPointer(32, uvName)
            elems.setInt(40, 0)
            elems.setInt(44, 16)
            elems.setInt(48, 0)
            elems.setInt(52, 8)
            elems.setInt(56, 0)
            elems.setInt(60, 0)
            val layoutOut = PointerByReference()
            checkHr(
                dev.callInt(11, elems, 2, vsBlob.callPtr(3), vsBlob.callLong(4), layoutOut),
                "CreateInputLayout"
            )
            inputLayout = ComPtr(layoutOut.value ?: throw IllegalStateException("CreateInputLayout 返回空"))
        } finally {
            vsBlob.release()
            psBlob.release()
        }

        // 混合状态：视频不透明 / 弹幕标准 alpha 混合（位图为直通 alpha）
        fun blendState(enable: Boolean): ComPtr {
            val desc = Memory(264)
            desc.clear()
            // RenderTarget[0] 在偏移 8：BlendEnable,SrcBlend,DestBlend,BlendOp,
            // SrcBlendAlpha,DestBlendAlpha,BlendOpAlpha,RenderTargetWriteMask
            desc.setInt(8, if (enable) 1 else 0)
            desc.setInt(12, 5)   // SRC_ALPHA
            desc.setInt(16, 6)   // INV_SRC_ALPHA
            desc.setInt(20, 1)   // OP_ADD
            desc.setInt(24, 2)   // SrcBlendAlpha = ONE
            desc.setInt(28, 6)   // DestBlendAlpha = INV_SRC_ALPHA
            desc.setInt(32, 1)   // OP_ADD
            desc.setInt(36, 0x0F)
            val out = PointerByReference()
            checkHr(dev.callInt(20, desc, out), "CreateBlendState")
            return ComPtr(out.value ?: throw IllegalStateException("CreateBlendState 返回空"))
        }
        blendOpaque = blendState(false)
        blendAlpha = blendState(true)

        // 光栅化：实心、不剔除、深度裁剪开
        val rsDesc = Memory(40)
        rsDesc.clear()
        rsDesc.setInt(0, 3)   // FillMode = SOLID
        rsDesc.setInt(4, 1)   // CullMode = NONE
        rsDesc.setInt(24, 1)  // DepthClipEnable
        val rsOut = PointerByReference()
        checkHr(dev.callInt(22, rsDesc, rsOut), "CreateRasterizerState")
        rasterizerState = ComPtr(rsOut.value ?: throw IllegalStateException("CreateRasterizerState 返回空"))

        // 采样器：线性 + clamp（视频 1:1 采样无损，弹幕纹理 1:1 贴图）
        val sampDesc = Memory(52)
        sampDesc.clear()
        sampDesc.setInt(0, 0x15)  // Filter = MIN_MAG_MIP_LINEAR
        sampDesc.setInt(4, 3)     // AddressU = CLAMP
        sampDesc.setInt(8, 3)     // AddressV
        sampDesc.setInt(12, 3)    // AddressW
        sampDesc.setInt(20, 1)    // MaxAnisotropy
        sampDesc.setInt(24, 1)    // ComparisonFunc = NEVER
        sampDesc.setFloat(44, 0f)
        sampDesc.setFloat(48, Float.MAX_VALUE)
        val sampOut = PointerByReference()
        checkHr(dev.callInt(23, sampDesc, sampOut), "CreateSamplerState")
        samplerState = ComPtr(sampOut.value ?: throw IllegalStateException("CreateSamplerState 返回空"))

        // 动态顶点缓冲（视频 1 四边形 + 弹幕最多 60 四边形，每顶点 16 字节）
        fun dynamicBuffer(byteWidth: Int, bindFlags: Int): ComPtr {
            val desc = Memory(24)
            desc.clear()
            desc.setInt(0, byteWidth)
            desc.setInt(4, 2)        // Usage = DYNAMIC
            desc.setInt(8, bindFlags)
            desc.setInt(12, 0x10000) // CPUAccess = WRITE
            val out = PointerByReference()
            checkHr(dev.callInt(3, desc, Pointer.NULL, out), "CreateBuffer")
            return ComPtr(out.value ?: throw IllegalStateException("CreateBuffer 返回空"))
        }
        vertexBuffer = dynamicBuffer((1 + 256) * 6 * 16, 1)  // VERTEX_BUFFER（视频 + 最多 256 条弹幕）
        constantBuffer = dynamicBuffer(16, 4)                // CONSTANT_BUFFER
    }

    private fun createRenderContext() {
        val lib = LibMpv.INSTANCE
        val mpv = mpvPtr ?: throw IllegalStateException("mpv 句柄不存在")
        val dev = device ?: throw IllegalStateException("device 不存在")
        fun cString(s: String): Memory {
            val b = s.toByteArray(Charsets.UTF_8)
            val m = Memory((b.size + 1).toLong())
            m.clear()
            m.write(0, b, 0, b.size)
            return m
        }
        val apiType = cString("d3d11")
        val renderer = cString("gpu-next")
        val initParams = Memory(8)
        initParams.setPointer(0, dev.ptr)
        // mpv_render_param 数组：每项 16 字节（int type + 填充 + void* data）
        val params = Memory(16 * 4)
        params.clear()
        params.setInt(0, MpvRenderParamType.API_TYPE)
        params.setPointer(8, apiType)
        params.setInt(16, MpvRenderParamType.D3D11_INIT_PARAMS)
        params.setPointer(24, initParams)
        params.setInt(32, MpvRenderParamType.RENDERER)
        params.setPointer(40, renderer)
        params.setInt(48, MpvRenderParamType.INVALID)
        val ctxOut = PointerByReference()
        val r = lib.mpv_render_context_create(ctxOut, mpv, params)
        if (r < 0) {
            throw IllegalStateException(
                "mpv_render_context_create(d3d11/gpu-next) 失败: ${lib.mpv_error_string(r) ?: r}"
            )
        }
        val ctx = ctxOut.value ?: throw IllegalStateException("mpv_render_context_create 返回空")
        if (ctx == Pointer.NULL) throw IllegalStateException("mpv_render_context_create 返回 NULL")
        renderCtx = ctx
        lib.mpv_render_context_set_update_callback(ctx, updateCallback, null)
    }

    // ---------- 渲染线程 ----------

    private fun renderLoop() {
        var lastStepNs = System.nanoTime()
        var lastPresentNs = 0L
        var presentedLast = false
        var firstPresentDone = false
        var hadVisible = false
        var lastDiagMs = System.currentTimeMillis()
        var lastErrLogMs = 0L
        var lastRebuildMs = 0L
        // 帧统计（5 秒窗口，与 AWT 面板同格式日志，阈值按 60fps 调整）
        var statCount = 0L
        var statTotalMs = 0.0
        var statMaxMs = 0.0
        var statDrop = 0L
        var statSevere = 0L
        var statLe20 = 0L
        var stat20to25 = 0L
        var stat25to40 = 0L
        var statGt40 = 0L
        var tickCount = 0L
        var tickTotalMs = 0.0
        var compCount = 0L
        var compTotalMs = 0.0
        var compMaxMs = 0.0
        var presentCount = 0L
        var videoRenderCount = 0L
        var diagUpdateFlags = 0L
        var diagInfoFlags = 0L
        var diagInfoRc = 0
        var diagTargetDeltaMs = 0L

        while (running) {
            try {
                val tickStartNs = System.nanoTime()
                // vsync 对齐：等 swapchain 帧延迟信号（上一帧已上屏才渲染下一帧）
                if (presentedLast) {
                    val handle = frameLatencyHandle
                    if (handle != null) {
                        try { kernel32().WaitForSingleObject(handle, 100) } catch (_: Throwable) { }
                    }
                    presentedLast = false
                }
                val resized = checkResize()
                val canvas = canvasProvider()
                val showing = canvas?.isShowing == true && clientWidth > 0 && clientHeight > 0

                // ---- mpv 视频帧调度 ----
                val lib = LibMpv.INSTANCE
                val ctx = renderCtx
                val mpv = mpvPtr
                var shouldRenderVideo = false
                var nextTargetUs = 0L
                var framePresent = false
                if (ctx != null && mpv != null) {
                    val updateFlags = lib.mpv_render_context_update(ctx)
                    val info = frameInfo(lib, ctx)
                    val flags = info.first
                    // target_time 实测为纳秒（与 mpv_get_time_us 的微秒差 1000 倍，
                    // 日志 targetDelta 以 1000 倍速增长证实），换算成微秒再比较；
                    // 之前直接比导致永远未到点、视频帧不渲染、画面冻住。
                    nextTargetUs = info.second / 1000
                    diagUpdateFlags = updateFlags
                    diagInfoFlags = flags
                    diagInfoRc = info.third
                    framePresent = (flags and MpvRenderFrameInfoFlag.PRESENT.toLong()) != 0L
                    val redraw = (flags and MpvRenderFrameInfoFlag.REDRAW.toLong()) != 0L
                    val nowUs = lib.mpv_get_time_us(mpv)
                    diagTargetDeltaMs = if (nextTargetUs > 0) (nextTargetUs - nowUs) / 1000 else 0L
                    // 以 update 的 FRAME 信号为准：mpv 说有新帧就渲染。
                    // 帧信息 target 只在明显未到点（>1 个 vsync）时推迟，避免提前上屏；
                    // 帧信息不可用（返回码<0 或无 PRESENT）时不拿它当门槛，否则画面会冻住。
                    val newFrame = (updateFlags and MpvRenderUpdateFlag.FRAME) != 0L
                    val infoUsable = info.third >= 0 && framePresent && nextTargetUs > 0
                    val due = !infoUsable || nextTargetUs <= nowUs + 17_000
                    shouldRenderVideo = when {
                        !offscreenValid -> true
                        newFrame && due -> true
                        framePresent && due -> true
                        redraw -> true
                        videoDirty && (isPausedProvider() || !framePresent) -> true
                        else -> false
                    }
                    if (shouldRenderVideo && showing) {
                        renderVideoFrame(lib, ctx)
                        videoRenderCount++
                        // 渲染过的帧 Present 后必须 report_swap，否则 mpv 的 flip 等待
                        // 可能卡住后续视频帧（画面冻住、声音继续）。
                        pendingSwapReport = true
                        videoDirty = false
                    } else {
                        shouldRenderVideo = false
                    }
                }

                // ---- 弹幕步进（真实 dt）----
                val nowNs = System.nanoTime()
                val dt = ((nowNs - lastStepNs) / 1_000_000_000.0).toFloat().coerceIn(0f, 0.1f)
                lastStepNs = nowNs
                val tp = try { timePosProvider() } catch (_: Throwable) { Double.NaN }
                if (tp.isFinite() && tp >= 0.0) {
                    try { engine.setCurrentTime(tp.toFloat()) } catch (_: Throwable) { }
                }
                val fontSize = (engine.fontSp * 1.5f).toInt().coerceAtLeast(12)
                if (logicalWidth > 0 && logicalHeight > 0) {
                    if (kotlin.math.abs(engine.viewWidth - logicalWidth) > 0.5f) {
                        engine.viewWidth = logicalWidth
                    }
                    if (kotlin.math.abs(engine.viewHeight - logicalHeight) > 0.5f) {
                        engine.viewHeight = logicalHeight
                    }
                    engine.recalcRows(fontSize.toFloat())
                }
                ensureFontMetrics(fontSize)
                val fm = fontMetrics
                if (fm != null && logicalWidth > 0) {
                    try {
                        engine.step(dt) { text -> DanmakuEmotes.width(text, fm) }
                    } catch (e: Throwable) {
                        val nowMs = System.currentTimeMillis()
                        if (nowMs - lastErrLogMs >= 5000) {
                            lastErrLogMs = nowMs
                            DebugLog.d("Danmaku", "GPU 弹幕 step 异常: ${e.message}")
                        }
                    }
                }
                val alphaInt = (255 * engine.alpha).toInt().coerceIn(26, 255)
                val strokeRadius = DanmakuBitmapCache.strokeRadiusOf(engine.strokePx)
                if (bitmapCache.configure(fontSize, alphaInt, strokeRadius, devScale)) {
                    clearTextures()
                }
                val nowMs = System.currentTimeMillis()
                val visible = if (engine.enabled) {
                    engine.items.filter { nowMs >= it.visibleAt && it.row >= 0 }
                } else {
                    emptyList()
                }
                for (d in visible) {
                    bitmapCache.request(d.text, d.color, fontSize, alphaInt, strokeRadius, devScale)
                }
                val danmakuActive = visible.isNotEmpty()

                // ---- 合成 + Present ----
                val needPresent = showing &&
                    (shouldRenderVideo || danmakuActive || hadVisible || resized || !firstPresentDone)
                if (needPresent) {
                    val compStartNs = System.nanoTime()
                    val presented = compositeAndPresent(visible, fontSize)
                    if (!presented) {
                        // 被遮挡/最小化：本帧没上屏，不计统计，稍等重试
                        hadVisible = danmakuActive
                        waitWake(50)
                        continue
                    }
                    val compMs = (System.nanoTime() - compStartNs) / 1_000_000.0
                    compCount++
                    compTotalMs += compMs
                    if (compMs > compMaxMs) compMaxMs = compMs
                    presentCount++
                    presentedLast = true
                    firstPresentDone = true
                    hadVisible = danmakuActive
                    if (danmakuActive) {
                        if (lastPresentNs != 0L) {
                            val intervalMs = (compStartNs - lastPresentNs) / 1_000_000.0
                            statCount++
                            statTotalMs += intervalMs
                            if (intervalMs > statMaxMs) statMaxMs = intervalMs
                            if (intervalMs > 25.0) statDrop++
                            if (intervalMs > 40.0) statSevere++
                            when {
                                intervalMs <= 20.0 -> statLe20++
                                intervalMs <= 25.0 -> stat20to25++
                                intervalMs <= 40.0 -> stat25to40++
                                else -> statGt40++
                            }
                        }
                        lastPresentNs = compStartNs
                    } else {
                        lastPresentNs = 0L
                    }
                } else {
                    hadVisible = danmakuActive
                    lastPresentNs = 0L
                    // 空闲等待：弹幕开启时 16ms 醒来步进/发射；新视频帧由 update 回调唤醒；
                    // 下一帧 target 更近时按 target 醒。
                    var waitMs = if (engine.enabled) 16L else 100L
                    if (mpv != null && nextTargetUs > 0) {
                        val remainMs = (nextTargetUs - lib.mpv_get_time_us(mpv)) / 1000
                        if (remainMs in 1 until waitMs) waitMs = remainMs
                    }
                    if (!showing) waitMs = maxOf(waitMs, 50L)
                    waitWake(waitMs)
                }
                tickCount++
                tickTotalMs += (System.nanoTime() - tickStartNs) / 1_000_000.0

                // ---- 5 秒诊断 ----
                val diagNow = System.currentTimeMillis()
                if (diagNow - lastDiagMs >= 5000) {
                    lastDiagMs = diagNow
                    DebugLog.d(
                        "Danmaku",
                        "GPU面板状态: 启用=${engine.enabled} 池=${engine.pool.size} 进度=${engine.currentTimeSec} " +
                            "视图=${logicalWidth.toInt()}x${logicalHeight.toInt()} swapchain=${swapWidth}x$swapHeight " +
                            "在屏=${engine.items.size} 缩放=$devScale"
                    )
                    val avg = if (statCount > 0) statTotalMs / statCount else 0.0
                    val avgTick = if (tickCount > 0) tickTotalMs / tickCount else 0.0
                    val avgComp = if (compCount > 0) compTotalMs / compCount else 0.0
                    fun r1(v: Double) = kotlin.math.round(v * 10) / 10.0
                    DebugLog.d(
                        "Danmaku",
                        "GPU帧统计：平均 ${r1(avg)}ms 最大 ${r1(statMaxMs)}ms 掉帧 ${statDrop} 次 严重 ${statSevere} 次 " +
                            "tick平均 ${r1(avgTick)}ms 合成平均 ${r1(avgComp)}ms 合成最大 ${r1(compMaxMs)}ms " +
                            "present次数 $presentCount 视频渲染 $videoRenderCount 次 缩放=$devScale " +
                            "间隔分布 ≤20ms=$statLe20 20~25ms=$stat20to25 25~40ms=$stat25to40 >40ms=$statGt40 " +
                            "upd=$diagUpdateFlags infoFlags=$diagInfoFlags infoRc=$diagInfoRc targetDelta=${diagTargetDeltaMs}ms"
                    )
                    statCount = 0; statTotalMs = 0.0; statMaxMs = 0.0
                    statDrop = 0; statSevere = 0
                    statLe20 = 0; stat20to25 = 0; stat25to40 = 0; statGt40 = 0
                    tickCount = 0; tickTotalMs = 0.0
                    compCount = 0; compTotalMs = 0.0; compMaxMs = 0.0
                    presentCount = 0; videoRenderCount = 0
                }
            } catch (e: Throwable) {
                if (!running) break
                val nowMs = System.currentTimeMillis()
                if (nowMs - lastErrLogMs >= 5000) {
                    lastErrLogMs = nowMs
                    DebugLog.d("Danmaku", "GPU 渲染循环异常: ${e.message}")
                }
                // 设备丢失（驱动重置/休眠唤醒）：重建 device+swapchain+render context
                val removed = try { device?.callInt(39) ?: 0 } catch (_: Throwable) { -1 }
                if (removed != 0 && nowMs - lastRebuildMs >= 5000) {
                    lastRebuildMs = nowMs
                    DebugLog.d("Danmaku", "GPU 设备丢失（reason=0x${removed.toUInt().toString(16)}），尝试重建")
                    try {
                        rebuildDevice()
                        DebugLog.d("Danmaku", "GPU 设备重建成功")
                    } catch (re: Throwable) {
                        DebugLog.d("Danmaku", "GPU 设备重建失败: ${re.message}")
                    }
                }
                waitWake(50)
            }
        }
    }

    /** 设备丢失后重建：释放旧 render context 与 D3D 对象，按当前画布重建全套。 */
    private fun rebuildDevice() {
        val lib = LibMpv.INSTANCE
        val ctx = renderCtx
        renderCtx = null
        if (ctx != null && ctx != Pointer.NULL) {
            try { lib.mpv_render_context_set_update_callback(ctx, null, null) } catch (_: Throwable) { }
            if (pendingSwapReport) {
                try { lib.mpv_render_context_report_swap(ctx) } catch (_: Throwable) { }
                pendingSwapReport = false
            }
            try { lib.mpv_render_context_free(ctx) } catch (_: Throwable) { }
        }
        releaseD3D()
        val canvas = canvasProvider() ?: throw IllegalStateException("视频画布不存在")
        if (!canvas.isDisplayable) throw IllegalStateException("视频画布未就绪")
        val hwnd = Win32Util.hwnd(canvas)
        if (hwnd == 0L) throw IllegalStateException("视频画布 HWND 无效")
        createDeviceAndSwapChain(hwnd)
        createPipelineObjects()
        createOffscreen(swapWidth, swapHeight)
        createRenderContext()
    }

    /** 读下一帧信息（flags, target_time 微秒, get_info 返回码）。 */
    private fun frameInfo(lib: LibMpv, ctx: Pointer): Triple<Long, Long, Int> {
        val infoMem = Memory(16)
        infoMem.clear()
        val param = Memory(16)
        param.clear()
        param.setInt(0, MpvRenderParamType.NEXT_FRAME_INFO)
        param.setPointer(8, infoMem)
        val r = lib.mpv_render_context_get_info(ctx, param)
        if (r < 0) return Triple(0L, 0L, r)
        return Triple(infoMem.getLong(0), infoMem.getLong(8), r)
    }

    /** mpv 把视频帧渲染到离屏纹理（BLOCK_FOR_TARGET_TIME=0，时序由本线程按 target_time 调度）。 */
    private fun renderVideoFrame(lib: LibMpv, ctx: Pointer) {
        val tex = offscreenTex ?: throw IllegalStateException("离屏纹理不存在")
        val fbo = Memory(8)
        fbo.setPointer(0, tex.ptr)
        val block = Memory(4)
        block.setInt(0, 0)
        val params = Memory(16 * 3)
        params.clear()
        params.setInt(0, MpvRenderParamType.D3D11_FBO)
        params.setPointer(8, fbo)
        params.setInt(16, MpvRenderParamType.BLOCK_FOR_TARGET_TIME)
        params.setPointer(24, block)
        params.setInt(32, MpvRenderParamType.INVALID)
        val r = lib.mpv_render_context_render(ctx, params)
        if (r < 0) {
            throw IllegalStateException("mpv_render_context_render 失败: ${lib.mpv_error_string(r) ?: r}")
        }
        offscreenValid = true
        // mpv 不恢复 D3D11 状态：合成前 ClearState 回默认，再设自己的状态。
        // 几何/曲面细分等 mpv 未触碰的阶段也必须保持默认，ClearState 一并保证。
        context?.callVoid(110)
    }

    /**
     * 跟随画布尺寸/HWND（窗口化/最大化/全屏/resize/重试换画布）。
     * 返回 true 表示 swapchain 刚重建或 resize，本帧需要 Present。
     */
    private fun checkResize(): Boolean {
        val canvas = canvasProvider() ?: return false
        if (!canvas.isDisplayable) return false
        // 同一 Canvas 对象复用已取的 HWND，避免每帧反射（peer 重建会换新 Canvas 对象）
        val hwnd = if (canvas === lastCanvas && currentHwnd != 0L) {
            currentHwnd
        } else {
            val h = try { Win32Util.hwnd(canvas) } catch (_: Throwable) { return false }
            if (h == 0L) return false
            lastCanvas = canvas
            h
        }
        val (w, h) = clientRect(hwnd) ?: return false
        clientWidth = w
        clientHeight = h
        // 设备缩放：客户区物理像素 / AWT 逻辑尺寸（200% 缩放时为 2.0）
        val scale = if (canvas.width > 0) {
            (w.toFloat() / canvas.width.toFloat()).let {
                if (it.isFinite() && it >= 1f) it.coerceAtMost(4f) else 1f
            }
        } else {
            try {
                (canvas.graphicsConfiguration?.defaultTransform?.scaleX ?: 1.0).toFloat()
                    .let { if (it.isFinite() && it >= 1f) it.coerceAtMost(4f) else 1f }
            } catch (_: Throwable) {
                1f
            }
        }
        devScale = scale
        logicalWidth = if (canvas.width > 0) canvas.width.toFloat() else w / scale
        logicalHeight = if (canvas.height > 0) canvas.height.toFloat() else h / scale

        if (hwnd != currentHwnd) {
            // 画布换了（错误重试新建 Canvas）：swapchain 绑新 HWND，device/render context 不变
            DebugLog.d("Danmaku", "GPU swapchain 跟随新画布 HWND，尺寸 ${w}x$h")
            releaseSwapChainOnly()
            createSwapChain(hwnd)
            createOffscreen(w, h)
            return true
        }
        if (w != swapWidth || h != swapHeight) {
            val swap = swapChain ?: return false
            val ctx = context
            // ResizeBuffers 前必须解绑并释放 backbuffer 引用
            ctx?.callVoid(110) // ClearState
            backBufferRtv?.release(); backBufferRtv = null
            backBuffer?.release(); backBuffer = null
            offscreenSrv?.release(); offscreenSrv = null
            offscreenTex?.release(); offscreenTex = null
            val hr = swap.callInt(13, 2, w, h, 0, 0x40)
            checkHr(hr, "ResizeBuffers(${w}x$h)")
            swapWidth = w
            swapHeight = h
            createBackBufferViews()
            createOffscreen(w, h)
            DebugLog.d("Danmaku", "GPU swapchain resize: ${w}x$h 缩放=$devScale")
            return true
        }
        return false
    }

    private fun releaseSwapChainOnly() {
        context?.callVoid(110)
        backBufferRtv?.release(); backBufferRtv = null
        backBuffer?.release(); backBuffer = null
        offscreenSrv?.release(); offscreenSrv = null
        offscreenTex?.release(); offscreenTex = null
        frameLatencyHandle?.let { h ->
            try { kernel32().CloseHandle(h) } catch (_: Throwable) { }
        }
        frameLatencyHandle = null
        swapChain?.release(); swapChain = null
        currentHwnd = 0
        swapWidth = 0
        swapHeight = 0
        offscreenValid = false
        videoDirty = true
    }

    private fun ensureFontMetrics(fontSize: Int) {
        if (metricsFontSize == fontSize && fontMetrics != null) return
        metricsFont = try {
            Font("Noto Sans CJK SC", Font.BOLD, fontSize)
        } catch (_: Throwable) {
            Font("SansSerif", Font.BOLD, fontSize)
        }
        val scratch = BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB)
        val g = scratch.createGraphics()
        g.font = metricsFont
        fontMetrics = g.fontMetrics
        fontAscent = fontMetrics?.ascent ?: fontSize
        g.dispose()
        metricsFontSize = fontSize
    }

    private fun clearTextures() {
        for ((_, t) in textures) {
            t.srv.release(); t.tex.release()
        }
        textures.clear()
    }

    /** 取弹幕纹理：位图未光栅化完返回 null（本帧跳过，下一帧补）；首次上传为 GPU 纹理后缓存。 */
    private fun textureFor(d: DanmakuEngine.Danmaku): GpuTexture? {
        val key = bitmapCache.key(d.text, d.color)
        textures[key]?.let {
            it.lastUseFrame = frameCounter
            return it
        }
        val entry = bitmapCache.get(key) ?: return null
        // 单帧上传封顶：突发大量新弹幕时分摊到后续帧，避免一帧上传几十张纹理造成尖峰
        if (uploadsThisFrame >= 8) return null
        uploadsThisFrame++
        if (d.textWidth < 0) d.textWidth = entry.textWidth
        val img = entry.image
        val w = img.width
        val h = img.height
        if (w <= 0 || h <= 0) return null
        val dev = device ?: return null
        // ARGB -> RGBA 字节（直通 alpha，与标准 alpha 混合对应）
        val pixels = IntArray(w * h)
        img.getRGB(0, 0, w, h, pixels, 0, w)
        val bytes = ByteArray(w * h * 4)
        var bi = 0
        for (argb in pixels) {
            bytes[bi++] = (argb shr 16).toByte()
            bytes[bi++] = (argb shr 8).toByte()
            bytes[bi++] = argb.toByte()
            bytes[bi++] = (argb shr 24).toByte()
        }
        val sysMem = Memory(bytes.size.toLong())
        sysMem.write(0, bytes, 0, bytes.size)
        val desc = Memory(44)
        desc.clear()
        desc.setInt(0, w)
        desc.setInt(4, h)
        desc.setInt(8, 1)
        desc.setInt(12, 1)
        desc.setInt(16, 28) // R8G8B8A8_UNORM
        desc.setInt(20, 1)
        desc.setInt(28, 0)  // Usage DEFAULT
        desc.setInt(32, 0x8) // Bind SRV
        val initData = Memory(24)
        initData.clear()
        initData.setPointer(0, sysMem)
        initData.setInt(8, w * 4) // SysMemPitch
        val texOut = PointerByReference()
        checkHr(dev.callInt(5, desc, initData, texOut), "CreateTexture2D(danmaku)")
        val tex = ComPtr(texOut.value ?: throw IllegalStateException("CreateTexture2D 返回空"))
        val srvOut = PointerByReference()
        val hr = dev.callInt(7, tex.ptr, Pointer.NULL, srvOut)
        if (hr < 0) {
            tex.release()
            checkHr(hr, "CreateShaderResourceView(danmaku)")
        }
        val srv = ComPtr(srvOut.value ?: throw IllegalStateException("CreateShaderResourceView 返回空"))
        val gpuTex = GpuTexture(tex, srv, w, h)
        gpuTex.lastUseFrame = frameCounter
        textures[key] = gpuTex
        // LRU 淘汰（不淘汰本帧在用的）
        while (textures.size > 500) {
            val eldest = textures.entries.firstOrNull { it.value.lastUseFrame < frameCounter } ?: break
            textures.remove(eldest.key)
            eldest.value.srv.release()
            eldest.value.tex.release()
        }
        return gpuTex
    }

    /** 合成一帧（视频纹理 + 弹幕四边形）并 Present(1) 与 vsync 对齐。返回是否真正上屏。 */
    private fun compositeAndPresent(visible: List<DanmakuEngine.Danmaku>, fontSize: Int): Boolean {
        val ctx = context ?: throw IllegalStateException("D3D context 不存在")
        val swap = swapChain ?: throw IllegalStateException("swapchain 不存在")
        val rtv = backBufferRtv ?: throw IllegalStateException("backbuffer RTV 不存在")
        frameCounter++
        uploadsThisFrame = 0

        // 收集本帧要画的弹幕（纹理就绪的才画，未就绪下一帧补，与 AWT 路径一致）
        val rowPitch = engine.rowPitchPx(fontSize.toFloat())
        val draws = ArrayList<DrawItem>(visible.size)
        for (d in visible.take(256)) {
            val tex = textureFor(d) ?: continue
            val baselineY = (d.row + 0.8f) * rowPitch
            // 设备像素取整：纹理 1:1 贴图不重采样，与 AWT 路径 translate+1/devScale 同效果
            val xDev = (d.x * devScale).roundToInt().toFloat()
            val yDev = ((baselineY - fontAscent - 4f) * devScale).roundToInt().toFloat()
            draws.add(DrawItem(tex, xDev, yDev))
        }

        // 顶点：视频四边形 + 每条弹幕一个四边形（位置为设备像素，uv 0..1）
        val quadCount = 1 + draws.size
        val verts = FloatArray(quadCount * 6 * 4)
        var vi = 0
        fun quad(x0: Float, y0: Float, x1: Float, y1: Float) {
            // 三角形 1: (x0,y0)(x1,y0)(x0,y1)；三角形 2: (x1,y0)(x1,y1)(x0,y1)
            verts[vi++] = x0; verts[vi++] = y0; verts[vi++] = 0f; verts[vi++] = 0f
            verts[vi++] = x1; verts[vi++] = y0; verts[vi++] = 1f; verts[vi++] = 0f
            verts[vi++] = x0; verts[vi++] = y1; verts[vi++] = 0f; verts[vi++] = 1f
            verts[vi++] = x1; verts[vi++] = y0; verts[vi++] = 1f; verts[vi++] = 0f
            verts[vi++] = x1; verts[vi++] = y1; verts[vi++] = 1f; verts[vi++] = 1f
            verts[vi++] = x0; verts[vi++] = y1; verts[vi++] = 0f; verts[vi++] = 1f
        }
        quad(0f, 0f, swapWidth.toFloat(), swapHeight.toFloat())
        for (item in draws) {
            quad(item.x, item.y, item.x + item.tex.width, item.y + item.tex.height)
        }

        // 上传顶点（动态缓冲 Map DISCARD）
        val vb = vertexBuffer ?: throw IllegalStateException("顶点缓冲不存在")
        val mapped = Memory(16)
        checkHr(ctx.callInt(14, vb.ptr, 0, 4 /* WRITE_DISCARD */, 0, mapped), "Map(vertexBuffer)")
        val vbPtr = mapped.getPointer(0) ?: throw IllegalStateException("Map 返回空指针")
        vbPtr.write(0, verts, 0, verts.size)
        ctx.callVoid(15, vb.ptr, 0) // Unmap

        // 常量缓冲：视口尺寸
        val cb = constantBuffer ?: throw IllegalStateException("常量缓冲不存在")
        val mappedCb = Memory(16)
        checkHr(ctx.callInt(14, cb.ptr, 0, 4 /* WRITE_DISCARD */, 0, mappedCb), "Map(constantBuffer)")
        val cbPtr = mappedCb.getPointer(0) ?: throw IllegalStateException("Map 返回空指针")
        cbPtr.setFloat(0, swapWidth.toFloat())
        cbPtr.setFloat(4, swapHeight.toFloat())
        cbPtr.setFloat(8, 0f)
        cbPtr.setFloat(12, 0f)
        ctx.callVoid(15, cb.ptr, 0)

        // 管线状态（mpv 渲染后状态已被 ClearState，这里全量设置自己的状态）
        ctx.callVoid(110) // ClearState
        val rtvArray = Memory(8)
        rtvArray.setPointer(0, rtv.ptr)
        ctx.callVoid(33, 1, rtvArray, Pointer.NULL) // OMSetRenderTargets
        val clearColor = Memory(16)
        clearColor.setFloat(0, 0f); clearColor.setFloat(4, 0f)
        clearColor.setFloat(8, 0f); clearColor.setFloat(12, 1f)
        ctx.callVoid(50, rtv.ptr, clearColor) // ClearRenderTargetView
        val viewport = Memory(24)
        viewport.setFloat(0, 0f)
        viewport.setFloat(4, 0f)
        viewport.setFloat(8, swapWidth.toFloat())
        viewport.setFloat(12, swapHeight.toFloat())
        viewport.setFloat(16, 0f)
        viewport.setFloat(20, 1f)
        ctx.callVoid(44, 1, viewport) // RSSetViewports
        rasterizerState?.let { ctx.callVoid(43, it.ptr) } // RSSetState
        ctx.callVoid(36, Pointer.NULL, 0) // OMSetDepthStencilState(null)
        inputLayout?.let { ctx.callVoid(17, it.ptr) } // IASetInputLayout
        ctx.callVoid(24, 4) // IASetPrimitiveTopology(TRIANGLELIST)
        val vbArray = Memory(8)
        vbArray.setPointer(0, vb.ptr)
        val stride = Memory(4); stride.setInt(0, 16)
        val offset = Memory(4); offset.setInt(0, 0)
        ctx.callVoid(18, 0, 1, vbArray, stride, offset) // IASetVertexBuffers
        vertexShader?.let { ctx.callVoid(11, it.ptr, Pointer.NULL, 0) } // VSSetShader
        pixelShader?.let { ctx.callVoid(9, it.ptr, Pointer.NULL, 0) } // PSSetShader
        val samplerArray = Memory(8)
        samplerState?.let { samplerArray.setPointer(0, it.ptr) }
        ctx.callVoid(10, 0, 1, samplerArray) // PSSetSamplers
        val cbArray = Memory(8)
        cbArray.setPointer(0, cb.ptr)
        ctx.callVoid(7, 0, 1, cbArray) // VSSetConstantBuffers

        // 视频四边形（不透明）
        if (offscreenValid && offscreenSrv != null) {
            blendOpaque?.let { ctx.callVoid(35, it.ptr, Pointer.NULL, -1) } // OMSetBlendState
            val srvArray = Memory(8)
            srvArray.setPointer(0, offscreenSrv!!.ptr)
            ctx.callVoid(8, 0, 1, srvArray) // PSSetShaderResources
            ctx.callVoid(13, 6, 0) // Draw
        }
        // 弹幕四边形（alpha 混合，逐条换纹理）
        if (draws.isNotEmpty()) {
            blendAlpha?.let { ctx.callVoid(35, it.ptr, Pointer.NULL, -1) }
            val srvArray = Memory(8)
            var startVertex = 6
            for (item in draws) {
                srvArray.setPointer(0, item.tex.srv.ptr)
                ctx.callVoid(8, 0, 1, srvArray)
                ctx.callVoid(13, 6, startVertex)
                startVertex += 6
            }
        }

        val hr = swap.callInt(8, 1, 0) // Present(1, 0)：vsync 对齐
        if (hr == DXGI_STATUS_OCCLUDED) {
            // 窗口被遮挡/最小化：不是错误；待报告的 swap 保留到真正上屏
            return false
        }
        checkHr(hr, "Present")
        if (pendingSwapReport) {
            pendingSwapReport = false
            val ctxPtr = renderCtx
            if (ctxPtr != null) {
                try { LibMpv.INSTANCE.mpv_render_context_report_swap(ctxPtr) } catch (_: Throwable) { }
            }
        }
        return true
    }

    private companion object {
        const val DXGI_STATUS_OCCLUDED = 0x087A0001

        val SHADER_SRC = """
            cbuffer Viewport : register(b0) {
                float2 viewport;
                float2 pad;
            };
            struct VSIn {
                float2 pos : POSITION;
                float2 uv : TEXCOORD0;
            };
            struct VSOut {
                float4 pos : SV_Position;
                float2 uv : TEXCOORD0;
            };
            VSOut VSMain(VSIn i) {
                VSOut o;
                o.pos = float4(i.pos.x / viewport.x * 2.0 - 1.0,
                               1.0 - i.pos.y / viewport.y * 2.0, 0.0, 1.0);
                o.uv = i.uv;
                return o;
            }
            Texture2D tex : register(t0);
            SamplerState samp : register(s0);
            float4 PSMain(VSOut i) : SV_Target {
                return tex.Sample(samp, i.uv);
            }
        """.trimIndent()
    }
}
