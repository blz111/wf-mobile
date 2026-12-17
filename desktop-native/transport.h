#pragma once
using std::wstring;
using std::runtime_error;
using namespace std::chrono_literals;

inline wstring env(const wchar_t* name) {
    wchar_t path[4096];
    DWORD n=GetEnvironmentVariableW(name,path,4096);
    return n && n<4096 ? path : L"";
}

inline wstring adbPath() {
    wchar_t path[MAX_PATH]{};
    GetModuleFileNameW(nullptr,path,MAX_PATH);
    auto dir=wstring(path).substr(0,wstring(path).find_last_of(L'\\'));
    for(auto& p : {env(L"ADB"),dir+L"\\adb.exe",dir+L"\\..\\..\\..\\desktop\\runtime\\adb.exe",
        env(L"ANDROID_HOME")+L"\\platform-tools\\adb.exe",env(L"ANDROID_SDK_ROOT")+L"\\platform-tools\\adb.exe",
        env(L"LOCALAPPDATA")+L"\\Android\\Sdk\\platform-tools\\adb.exe"}) {
        if(p.size()>2 && p[1]==L':' && GetFileAttributesW(p.c_str())!=INVALID_FILE_ATTRIBUTES) return p;
    }
    DWORD n=SearchPathW(nullptr,L"adb.exe",nullptr,MAX_PATH,path,nullptr);
    if(n && n<MAX_PATH) return path;
    throw runtime_error("未找到 adb.exe，请设置 ADB 环境变量");
}

// Only short replies (serial number / dynamically allocated port) use stdout.
inline wstring adb(const wstring& args) {
    auto exe=adbPath();
    wstring cmd=L"\""+exe+L"\" "+args;
    SECURITY_ATTRIBUTES sa{sizeof(sa),nullptr,TRUE};
    HANDLE rd,wr;
    if(!CreatePipe(&rd,&wr,&sa,0)) throw runtime_error("ADB 管道创建失败");
    SetHandleInformation(rd,HANDLE_FLAG_INHERIT,0);
    STARTUPINFOW si{sizeof(si)};
    si.dwFlags=STARTF_USESTDHANDLES;
    si.hStdOutput=wr;
    PROCESS_INFORMATION pi{};
    BOOL ok=CreateProcessW(exe.c_str(),&cmd[0],nullptr,nullptr,TRUE,CREATE_NO_WINDOW,nullptr,nullptr,&si,&pi);
    CloseHandle(wr);
    DWORD code=1,n=0;
    char buf[512]{};
    if(ok) {
        if(WaitForSingleObject(pi.hProcess,6000)==WAIT_OBJECT_0) GetExitCodeProcess(pi.hProcess,&code);
        else TerminateProcess(pi.hProcess,1);
        CloseHandle(pi.hThread);
        CloseHandle(pi.hProcess);
        DWORD available=0;
        if(PeekNamedPipe(rd,nullptr,0,nullptr,&available,nullptr) && available)
            ReadFile(rd,buf,sizeof(buf)-1,&n,nullptr);
    }
    CloseHandle(rd);
    if(code) throw runtime_error("ADB 连接失败，请只连接一台 USB 手机并允许调试");
    while(n && isspace((unsigned char)buf[n-1])) --n;
    return wstring(buf,buf+n);
}
struct Forward {
    wstring device;
    int port=0;
    Forward(const wstring& serial,const wchar_t* name) : device(L"-s "+serial+L" forward ") {
        port=_wtoi(adb(device+L"tcp:0 localabstract:"+name).c_str());
        if(port<=0 || port>65535) throw runtime_error("ADB 未分配有效端口");
    }
    ~Forward() { try { adb(device+L"--remove tcp:"+std::to_wstring(port)); } catch(...) {} }
};

struct Channel {
    std::mutex lock;
    SOCKET fd=INVALID_SOCKET;
    bool cancelled=false;

    void interrupt() {
        std::lock_guard<std::mutex> g(lock);
        cancelled=true;
        if(fd!=INVALID_SOCKET) shutdown(fd,SD_BOTH);
    }
    void closeSocket() {
        std::lock_guard<std::mutex> g(lock);
        if(fd!=INVALID_SOCKET) closesocket(fd);
        fd=INVALID_SOCKET;
    }
    ~Channel() { closeSocket(); }
    void read(void* data,int size) {
        auto p=(char*)data;
        while(size>0) {
            int n=recv(fd,p,size,0);
            if(n<=0) throw runtime_error("手机端连接中断或超时");
            p+=n; size-=n;
        }
    }
    void open(int port,void* hello,int bytes,int attempts) {
        for(;;) {
            {
                std::lock_guard<std::mutex> g(lock);
                if(cancelled) throw runtime_error("已取消");
                fd=socket(AF_INET,SOCK_STREAM,IPPROTO_TCP);
                if(fd==INVALID_SOCKET) throw runtime_error("socket");
            }
            sockaddr_in addr{};
            addr.sin_family=AF_INET;
            addr.sin_port=htons((u_short)port);
            addr.sin_addr.s_addr=htonl(INADDR_LOOPBACK);
            int yes=1,timeout=3000;
            setsockopt(fd,IPPROTO_TCP,TCP_NODELAY,(char*)&yes,sizeof yes);
            setsockopt(fd,SOL_SOCKET,SO_RCVTIMEO,(char*)&timeout,sizeof timeout);
            setsockopt(fd,SOL_SOCKET,SO_SNDTIMEO,(char*)&timeout,sizeof timeout);
            if(!connect(fd,(sockaddr*)&addr,sizeof addr)) {
                try { read(hello,bytes); return; } catch(const runtime_error&) {}
            }
            closeSocket();
            if(--attempts<=0) throw runtime_error("请在手机助手启动游戏，并断开其他投屏窗口");
            Sleep(100);
        }
    }
    bool command(char op,int a=0,int b=0) {
        char data[9]={op};
        uint32_t args[]={htonl(a),htonl(b)};
        memcpy(data+1,args,8);
        int len=(op=='P'||op=='S'||op=='E')?1:9;
        for(int off=0;off<len;) {
            int n=send(fd,data+off,len-off,0);
            if(n<=0) throw runtime_error("键鼠发送失败");
            off+=n;
        }
        if(op=='S'||op=='E'||op=='F') {
            char ack;
            read(&ack,1);
            return ack==1;
        }
        return true;
    }
};
