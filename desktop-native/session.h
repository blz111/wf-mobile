#pragma once
#include "transport.h"
#include "video.h"

enum { READY=WM_APP+1, DONE, STATUS, CAPTURED, RETRY };

inline wstring wide(const char* msg) {
    int n=MultiByteToWideChar(CP_UTF8,0,msg,-1,nullptr,0);
    wstring result(n,0);
    MultiByteToWideChar(CP_UTF8,0,msg,-1,&result[0],n);
    result.resize(n-1);
    return result;
}

struct Session {
    HWND window,canvas;
    int fps;
    bool direct;
    Channel control,video;
    std::atomic<bool> stopped{false};
    std::atomic<int> decoded{0},submitted{0};
    struct Event {char op; int a,b;};
    std::deque<Event> queue;
    std::mutex mutex;
    std::condition_variable wake;
    std::thread worker;

    Session(HWND w,HWND c,int rate,bool d):window(w),canvas(c),fps(rate),direct(d){}
    void status(const wstring& s) {
        PostMessage(window,STATUS,0,(LPARAM)new wstring(s));
    }
    void stop() {
        stopped=true;
        control.interrupt();
        video.interrupt();
        wake.notify_all();
    }
    void push(char op,int a=0,int b=0) {
        std::lock_guard<std::mutex> g(mutex);
        if(stopped) return;
        if(op=='E') queue.clear();
        if(op=='M' && !queue.empty() && queue.back().op=='M') {
            queue.back().a+=a; queue.back().b+=b;
        } else if(queue.size()<512) queue.push_back({op,a,b});
        else { status(L"键鼠发送积压，已断开"); stop(); }
        wake.notify_one();
    }
    void controls() {
        try {
            while(!stopped) {
                Event e{'P',0,0};
                {
                    std::unique_lock<std::mutex> g(mutex);
                    wake.wait_for(g,1s,[&]{return stopped || !queue.empty();});
                    if(stopped) return;
                    if(!queue.empty()) {e=queue.front();queue.pop_front();}
                }
                bool accepted=control.command(e.op,e.a,e.b);
                if(e.op=='S') PostMessage(window,CAPTURED,accepted,e.a);
                if(e.op=='E' && !accepted) throw runtime_error("手机未释放接管");
            }
        } catch(const std::exception& e) {
            if(!stopped) status(L"键鼠连接断开 · "+wide(e.what()));
            stop();
        }
    }

    // Compressed packets stay ordered. Only replace frames after decoding.
    void stream(int port,int& failures) {
        uint32_t hello[3];
        video.open(port,hello,sizeof hello,failures ? 2 : 12);
        bool actualDirect=!memcmp(hello,"WFD1",4);
        if((!actualDirect && memcmp(hello,"WFV1",4)) || !hello[1] || !hello[2])
            throw runtime_error("视频握手失败");
        int timeout=8000;
        setsockopt(video.fd,SOL_SOCKET,SO_RCVTIMEO,(char*)&timeout,sizeof timeout);
        Decoder dec;
        dec.open();
        std::mutex m;
        std::condition_variable changed;
        Frame latest;
        bool done=false;
        std::exception_ptr renderError,readError;
        std::thread render([&]{
            try {
                Presenter view;
                view.open(dec,canvas);
                bool first=true;
                while(!stopped) {
                    std::unique_lock<std::mutex> g(m);
                    changed.wait(g,[&]{return done || latest;});
                    if(done) break;
                    g.unlock();
                    DWORD wait=WaitForSingleObject(view.slot,100);
                    if(wait==WAIT_TIMEOUT) continue;
                    if(wait!=WAIT_OBJECT_0) throw runtime_error("DXGI 等待失败");
                    g.lock();
                    Frame frame=std::move(latest);
                    g.unlock();
                    view.draw(*frame);
                    ++submitted;
                    if(first) {
                        first=false;
                        status((actualDirect?L"直连  ·  ":L"兼容  ·  ")+std::to_wstring(frame->width)+
                            L" × "+std::to_wstring(frame->height)+L"  ·  D3D11VA  ·  "+dec.gpu);
                        PostMessage(window,READY,0,0);
                    }
                }
            } catch(...) {
                renderError=std::current_exception();
                shutdown(video.fd,SD_BOTH);
            }
        });
        try {
            std::vector<uint8_t> config;
            auto start=GetTickCount64();
            bool first=true;
            while(!stopped) {
                uint32_t header[3];
                video.read(header,sizeof header);
                auto size=ntohl(header[2]);
                if(first && GetTickCount64()-start>8000) throw runtime_error("等待首帧超时");
                if(!size && !header[0] && !header[1]) continue;
                if(!size || size>32*1024*1024) throw runtime_error("视频包长度异常");
                if(ntohl(header[0])&0x80000000u) {
                    config.resize(size);
                    video.read(config.data(),size);
                    continue;
                }
                auto dst=dec.allocate(config.size()+size);
                if(!config.empty()) memcpy(dst,config.data(),config.size());
                video.read(dst+config.size(),size);
                config.clear();
                dec.decode([&](Frame frame){
                    if(first) { first=false; start=GetTickCount64(); }
                    if(GetTickCount64()-start>=5000) failures=0;
                    ++decoded;
                    std::lock_guard<std::mutex> g(m);
                    latest=std::move(frame);
                    changed.notify_one();
                });
            }
        } catch(...) { readError=std::current_exception(); }
        { std::lock_guard<std::mutex> g(m); done=true; }
        changed.notify_one();
        render.join();
        dec.context->ClearState();
        dec.context->Flush();
        if(renderError) std::rethrow_exception(renderError);
        if(readError) std::rethrow_exception(readError);
    }
    void run() {
        auto serial=adb(L"-d get-serialno");
        if(serial.empty() || serial==L"unknown" || serial.find_first_not_of(L"0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz._-")!=wstring::npos)
            throw runtime_error("请连接一台 USB 手机并允许调试");
        if(stopped) return;
        Forward keys(serial,L"wf-mobile-desktop-v1"),frames(serial,L"wf-mobile-video-v1");
        uint32_t hello[2];
        control.open(keys.port,hello,sizeof hello,12);
        if(memcmp(hello,"WFM1",4)||!hello[1]) throw runtime_error("虚拟屏未就绪");
        if((direct || fps!=60) && !control.command('F',fps,direct)) throw runtime_error("手机不支持所选投屏设置");
        std::thread sender([this]{controls();});
        int failures=0;
        while(!stopped) {
            try { stream(frames.port,failures); }
            catch(const std::exception& e) {
                video.closeSocket();
                if(stopped) break;
                if(++failures>3) { status(wide(e.what())); break; }
                PostMessage(window,RETRY,0,0);
                status(L"视频重连 "+std::to_wstring(failures)+L"/3 · "+wide(e.what()));
                Sleep(200*failures);
            }
        }
        stop();
        sender.join();
    }
    void start() {
        worker=std::thread([this]{
            try {run();} catch(const std::exception& e) {if(!stopped) status(wide(e.what()));}
            PostMessage(window,DONE,0,0);
        });
    }
    ~Session(){ if(worker.joinable()) worker.join(); }
};
