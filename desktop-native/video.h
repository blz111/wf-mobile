#pragma once
#include <d3d11.h>
#include <dxgi1_3.h>
#include <d3d10.h>
extern "C" {
#include <libavcodec/avcodec.h>
#include <libavutil/hwcontext_d3d11va.h>
}

template<class T> struct Com {
    T* p = nullptr;
    Com() = default;
    Com(const Com&) = delete;
    Com& operator=(const Com&) = delete;
    T* operator->() const { return p; }
    void reset() { if (p) p->Release(); p = nullptr; }
    T** put() { reset(); return &p; }
    ~Com() { reset(); }
};

inline void check(HRESULT hr, const char* op) {
    if (FAILED(hr)) {
        char msg[128];
        sprintf_s(msg, "%s (0x%08lX)", op, (unsigned long)hr);
        throw std::runtime_error(msg);
    }
}
inline void ffcheck(int code, const char* op) {
    if (code >= 0) return;
    char msg[256] = {};
    av_strerror(code, msg, sizeof(msg));
    throw std::runtime_error(std::string(op) + ": " + msg);
}

struct FreeFrame { void operator()(AVFrame* f) const { av_frame_free(&f); } };
using Frame = std::unique_ptr<AVFrame, FreeFrame>;

struct Decoder {
    AVCodecContext* codec = nullptr;
    AVBufferRef* hardware = nullptr;
    AVPacket* packet = nullptr;
    Frame decoded;
    ID3D11Device* device = nullptr;
    Com<ID3D11DeviceContext> context;
    std::wstring gpu;

    void open() {
        ffcheck(av_hwdevice_ctx_create(&hardware, AV_HWDEVICE_TYPE_D3D11VA, nullptr, nullptr, 0),
                "D3D11VA device");
        auto* hw = reinterpret_cast<AVHWDeviceContext*>(hardware->data);
        device = static_cast<AVD3D11VADeviceContext*>(hw->hwctx)->device;
        device->GetImmediateContext(context.put());
        Com<ID3D10Multithread> sync;
        check(context->QueryInterface(IID_PPV_ARGS(sync.put())), "D3D multithread");
        sync->SetMultithreadProtected(TRUE);
        Com<IDXGIDevice> dx;
        Com<IDXGIAdapter> adapter;
        check(device->QueryInterface(IID_PPV_ARGS(dx.put())), "DXGI device");
        check(dx->GetAdapter(adapter.put()), "DXGI adapter");
        DXGI_ADAPTER_DESC desc{};
        check(adapter->GetDesc(&desc), "GPU name");
        gpu = desc.Description;
        const AVCodec* h264 = avcodec_find_decoder(AV_CODEC_ID_H264);
        if (!h264) throw std::runtime_error("No H.264 decoder");
        codec = avcodec_alloc_context3(h264);
        decoded.reset(av_frame_alloc());
        packet = av_packet_alloc();
        if (!codec || !packet || !decoded) throw std::bad_alloc();
        codec->hw_device_ctx = av_buffer_ref(hardware);
        if (!codec->hw_device_ctx) throw std::bad_alloc();
        codec->thread_count = 1;
        codec->flags |= AV_CODEC_FLAG_LOW_DELAY;
        codec->get_format = [](AVCodecContext*, const AVPixelFormat* formats) {
            for (; *formats != AV_PIX_FMT_NONE; ++formats)
                if (*formats == AV_PIX_FMT_D3D11) return *formats;
            return AV_PIX_FMT_NONE;
        };
        ffcheck(avcodec_open2(codec, h264, nullptr), "H.264 open");
    }

    uint8_t* allocate(size_t size) {
        av_packet_unref(packet);
        ffcheck(av_new_packet(packet, (int)size), "AVPacket");
        return packet->data;
    }
    template<typename Callback> void decode(Callback submit) {
        ffcheck(avcodec_send_packet(codec, packet), "H.264 packet");
        for (;;) {
            int ret = avcodec_receive_frame(codec, decoded.get());
            if (ret == AVERROR(EAGAIN) || ret == AVERROR_EOF) return;
            ffcheck(ret, "H.264 decode");
            if (decoded->format != AV_PIX_FMT_D3D11) throw std::runtime_error("No D3D11 frame");
            Frame frame(av_frame_clone(decoded.get()));
            av_frame_unref(decoded.get());
            if (!frame) throw std::bad_alloc();
            submit(std::move(frame));
        }
    }
    ~Decoder() {
        av_packet_free(&packet);
        avcodec_free_context(&codec);
        av_buffer_unref(&hardware);
    }
};

// Decoder and video processor share the same device. No CPU image transfer.
struct Presenter {
    Com<IDXGISwapChain2> chain;
    Com<ID3D11VideoDevice> video;
    Com<ID3D11VideoContext> ctx;
    Com<ID3D11VideoProcessorEnumerator> enumerator;
    Com<ID3D11VideoProcessor> processor;
    Com<ID3D11VideoProcessorOutputView> output;
    HANDLE slot = nullptr;
    HWND window = nullptr;
    UINT width = 0, height = 0, srcW = 0, srcH = 0;
    static constexpr UINT flags = DXGI_SWAP_CHAIN_FLAG_FRAME_LATENCY_WAITABLE_OBJECT;

    void open(Decoder& dec, HWND hwnd) {
        window = hwnd;
        Com<IDXGIDevice> dx;
        Com<IDXGIAdapter> adapter;
        Com<IDXGIFactory2> factory;
        check(dec.device->QueryInterface(IID_PPV_ARGS(dx.put())), "DXGI");
        check(dx->GetAdapter(adapter.put()), "Adapter");
        check(adapter->GetParent(IID_PPV_ARGS(factory.put())), "DXGI factory");
        check(dec.device->QueryInterface(IID_PPV_ARGS(video.put())), "Video device");
        check(dec.context->QueryInterface(IID_PPV_ARGS(ctx.put())), "Video context");
        DXGI_SWAP_CHAIN_DESC1 sc{};
        sc.Width = sc.Height = 16;
        sc.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
        sc.SampleDesc.Count = 1;
        sc.BufferUsage = DXGI_USAGE_RENDER_TARGET_OUTPUT;
        sc.BufferCount = 2;
        sc.SwapEffect = DXGI_SWAP_EFFECT_FLIP_DISCARD;
        sc.Flags = flags;
        Com<IDXGISwapChain1> base;
        check(factory->CreateSwapChainForHwnd(dec.device, window, &sc, nullptr, nullptr, base.put()), "Swap chain");
        factory->MakeWindowAssociation(window, DXGI_MWA_NO_ALT_ENTER);
        check(base->QueryInterface(IID_PPV_ARGS(chain.put())), "DXGI 1.3");
        check(chain->SetMaximumFrameLatency(1), "Frame latency");
        slot = chain->GetFrameLatencyWaitableObject();
        if (!slot) throw std::runtime_error("No DXGI frame slot");
    }

    void resize(UINT w, UINT h, UINT sw, UINT sh) {
        output.reset();
        processor.reset();
        enumerator.reset();
        check(chain->ResizeBuffers(0, w, h, DXGI_FORMAT_UNKNOWN, flags), "Resize");
        D3D11_VIDEO_PROCESSOR_CONTENT_DESC desc{};
        desc.InputFrameFormat = D3D11_VIDEO_FRAME_FORMAT_PROGRESSIVE;
        desc.InputWidth = sw; desc.InputHeight = sh;
        desc.OutputWidth = w; desc.OutputHeight = h;
        desc.InputFrameRate = desc.OutputFrameRate = {60, 1};
        desc.Usage = D3D11_VIDEO_USAGE_PLAYBACK_NORMAL;
        check(video->CreateVideoProcessorEnumerator(&desc, enumerator.put()), "Video formats");
        check(video->CreateVideoProcessor(enumerator.p, 0, processor.put()), "Video processor");
        Com<ID3D11Texture2D> buffer;
        check(chain->GetBuffer(0, IID_PPV_ARGS(buffer.put())), "Back buffer");
        D3D11_VIDEO_PROCESSOR_OUTPUT_VIEW_DESC out{};
        out.ViewDimension = D3D11_VPOV_DIMENSION_TEXTURE2D;
        check(video->CreateVideoProcessorOutputView(buffer.p, enumerator.p, &out, output.put()), "Output view");
        ctx->VideoProcessorSetStreamAutoProcessingMode(processor.p, 0, FALSE);
        ctx->VideoProcessorSetStreamFrameFormat(processor.p, 0, D3D11_VIDEO_FRAME_FORMAT_PROGRESSIVE);
        RECT src{0,0,(LONG)sw,(LONG)sh};
        LONG dw = std::min(w, h * sw / sh), dh = std::min(h, w * sh / sw);
        LONG x = (w - dw) / 2, y = (h - dh) / 2;
        RECT dest{x, y, x+dw, y+dh};
        ctx->VideoProcessorSetStreamSourceRect(processor.p, 0, TRUE, &src);
        ctx->VideoProcessorSetStreamDestRect(processor.p, 0, TRUE, &dest);
        D3D11_VIDEO_COLOR bg{};
        bg.RGBA.A = 1;
        ctx->VideoProcessorSetOutputBackgroundColor(processor.p, FALSE, &bg);
        width=w; height=h; srcW=sw; srcH=sh;
    }

    void draw(AVFrame& frame) {
        RECT r{};
        if (!GetClientRect(window, &r) || r.right < 2 || r.bottom < 2) return;
        if (width != UINT(r.right) || height != UINT(r.bottom) ||
            srcW != UINT(frame.width) || srcH != UINT(frame.height))
            resize(r.right,r.bottom,frame.width,frame.height);
        auto texture = reinterpret_cast<ID3D11Texture2D*>(frame.data[0]);
        D3D11_VIDEO_PROCESSOR_INPUT_VIEW_DESC in{};
        in.ViewDimension = D3D11_VPIV_DIMENSION_TEXTURE2D;
        in.Texture2D.ArraySlice = (UINT)(uintptr_t)frame.data[1];
        Com<ID3D11VideoProcessorInputView> input;
        check(video->CreateVideoProcessorInputView(texture, enumerator.p, &in, input.put()), "D3D11VA input");
        D3D11_VIDEO_PROCESSOR_COLOR_SPACE color{};
        color.YCbCr_Matrix = frame.colorspace == AVCOL_SPC_BT709;
        color.Nominal_Range = frame.color_range == AVCOL_RANGE_JPEG ? 2 : 1;
        ctx->VideoProcessorSetStreamColorSpace(processor.p, 0, &color);
        D3D11_VIDEO_PROCESSOR_STREAM stream{};
        stream.Enable = TRUE;
        stream.pInputSurface = input.p;
        check(ctx->VideoProcessorBlt(processor.p, output.p, 0, 1, &stream), "GPU YUV conversion");
        check(chain->Present(0, 0), "Present");
    }
    ~Presenter() { if (slot) CloseHandle(slot); }
};
