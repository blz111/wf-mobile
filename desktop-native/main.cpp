#define _WIN32_WINNT 0x0A00
#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include <winsock2.h>
#include <windows.h>
#include <thread>
#include <memory>
#include <mutex>
#include <condition_variable>
#include <atomic>
#include <chrono>
#include <algorithm>
#include <stdexcept>
#include <string>
#include <vector>
#include <deque>
#include <commctrl.h>
#include <dwmapi.h>
#include <objidl.h>
namespace Gdiplus { using std::min; using std::max; }
#include <gdiplus.h>
#include "session.h"
#include "input.h"

namespace {
HWND window,canvas,buttons[5];

std::unique_ptr<Session> session;
Input input;
bool ready=false,closing=false,full=false,direct=true;
int fps=60;
WINDOWPLACEMENT placement{sizeof(placement)};
wstring message=L"等待连接",stats;
ULONGLONG lastTick;

enum {CONNECT=1,TAKE,MODE,RATE,FULL};
}
#include "chrome.h"
namespace {

void logLine(const wstring& s) {
    auto dir=env(L"LOCALAPPDATA")+L"\\wf-mobile";
    CreateDirectory(dir.c_str(),nullptr);
    dir+=L"\\logs";
    CreateDirectory(dir.c_str(),nullptr);
    FILE* f=nullptr;
    if(!_wfopen_s(&f,(dir+L"\\native.log").c_str(),L"a, ccs=UTF-8")) {
        SYSTEMTIME t;
        GetLocalTime(&t);
        fwprintf(f,L"%04d-%02d-%02d %02d:%02d:%02d  %ls\n",t.wYear,t.wMonth,t.wDay,t.wHour,t.wMinute,t.wSecond,s.c_str());
        fclose(f);
    }
}
void refresh() {
    SetWindowText(buttons[0],session?L"断开":L"连接");
    SetWindowText(buttons[1],input.requested?L"释放键鼠  F10":L"接管键鼠  F10");
    EnableWindow(buttons[1],ready);
    SetWindowText(buttons[2],direct?L"直连模式":L"兼容模式");
    SetWindowText(buttons[3],fps==60?L"60 FPS":L"30 FPS");
    EnableWindow(buttons[2],!session);
    EnableWindow(buttons[3],!session);
    ShowWindow(canvas,session?SW_SHOWNA:SW_HIDE);
    for(auto b:buttons) InvalidateRect(b,nullptr,FALSE);
    InvalidateRect(window,nullptr,FALSE);
}
void release() { input.release(session.get());refresh(); }
void act(int id) {
    if(closing) return;
    if(id==CONNECT) {
        if(session) {
            ready=false;
            release();
            session->stop();
            EnableWindow(buttons[0],FALSE);
            message=L"正在断开…";
        } else {
            message=L"正在连接手机…";
            logLine(message);
            session.reset(new Session(window,canvas,fps,direct));
            session->start();
        }
    } else if(id==TAKE && ready) {
        if(input.requested) release();
        else {
            input.requested=true;
            session->push('S',++input.generation);
        }
    } else if((id==MODE || id==RATE) && !session) {
        HMENU menu=CreatePopupMenu();
        AppendMenu(menu,MF_STRING,1,id==MODE?L"直连模式":L"60 FPS");
        AppendMenu(menu,MF_STRING,2,id==MODE?L"兼容模式":L"30 FPS");
        CheckMenuRadioItem(menu,1,2,(id==MODE?direct:fps==60)?1:2,MF_BYCOMMAND);
        RECT r;
        GetWindowRect(buttons[id-1],&r);
        int choice=TrackPopupMenu(menu,TPM_RETURNCMD|TPM_NONOTIFY,r.left,r.bottom+4,0,window,nullptr);
        DestroyMenu(menu);
        if(choice && id==MODE) direct=choice==1;
        if(choice && id==RATE) fps=choice==1?60:30;
    } else if(id==FULL) {
        full=!full;
        if(full) {
            GetWindowPlacement(window,&placement);
            MONITORINFO mi{sizeof mi};
            GetMonitorInfo(MonitorFromWindow(window,MONITOR_DEFAULTTONEAREST),&mi);
            auto r=mi.rcMonitor;
            SetWindowLongPtr(window,GWL_STYLE,WS_POPUP|WS_VISIBLE|WS_CLIPCHILDREN);
            SetWindowPos(window,HWND_TOP,r.left,r.top,r.right-r.left,r.bottom-r.top,SWP_FRAMECHANGED);
        } else {
            SetWindowLongPtr(window,GWL_STYLE,WS_OVERLAPPEDWINDOW|WS_VISIBLE|WS_CLIPCHILDREN);
            SetWindowPlacement(window,&placement);
            SetWindowPos(window,nullptr,0,0,0,0,SWP_NOMOVE|SWP_NOSIZE|SWP_NOZORDER|SWP_FRAMECHANGED);
        }
        SendMessage(window,WM_SIZE,0,0);
    }
    SetFocus(window);
    refresh();
}
LRESULT CALLBACK proc(HWND h,UINT msg,WPARAM w,LPARAM l) {
    switch(msg) {
    case WM_GETMINMAXINFO:
        ((MINMAXINFO*)l)->ptMinTrackSize={chrome::px(800),chrome::px(466)};return 0;
    case WM_SIZE: {
        if(!canvas || w==SIZE_MINIMIZED) break;
        RECT r;GetClientRect(h,&r);
        using chrome::px;
        int widths[]={84,154,126,116,126};
        int x[]={r.right-px(402),r.right-px(308),px(126),px(260),r.right-px(144)};
        for(int i=0;i<5;i++) {
            MoveWindow(buttons[i],x[i],px(11),px(widths[i]),px(36),TRUE);
            ShowWindow(buttons[i],full?SW_HIDE:SW_SHOWNA);
        }
        MoveWindow(canvas,0,full?0:px(chrome::top),r.right,
                   std::max(1L,r.bottom-(full?0:px(chrome::top)+px(chrome::bottom))),TRUE);
        if(input.active) input.center(canvas);
        InvalidateRect(h,nullptr,FALSE);
        return 0;
    }
    case WM_DRAWITEM:
        chrome::button(*(DRAWITEMSTRUCT*)l,session!=nullptr,input.requested,direct,fps);
        return TRUE;
    case WM_PAINT: {
        PAINTSTRUCT ps;
        HDC dc=BeginPaint(h,&ps);
        RECT r;GetClientRect(h,&r);
        if(!full || !session) chrome::paint(dc,r.right,r.bottom,ready,session!=nullptr,message,stats);
        EndPaint(h,&ps);return 0;
    }
    case WM_COMMAND:
        if((HWND)l==canvas) {
            if(HIWORD(w)==STN_DBLCLK) act(FULL);
            else SetFocus(h);
        } else if(HIWORD(w)==BN_CLICKED) act(LOWORD(w));
        return 0;
    case WM_ACTIVATEAPP: if(!w && input.requested) release();break;
    case WM_INPUT:
        if(input.active && GET_RAWINPUT_CODE_WPARAM(w)==RIM_INPUT) input.mouse(*session,l);
        break;
    case WM_SETCURSOR: if(input.active) {SetCursor(nullptr);return TRUE;} break;
    case STATUS: {
        std::unique_ptr<wstring> s((wstring*)l);
        message=*s;logLine(message);InvalidateRect(h,nullptr,FALSE);return 0;
    }
    case READY:
        if(session && !session->stopped) {
            ready=true;lastTick=GetTickCount64();
            session->decoded=0;session->submitted=0;
            refresh();
        }
        return 0;
    case CAPTURED:
        if(input.requested && l==input.generation) {
            if(!w || GetForegroundWindow()!=h || !input.take(h,canvas)) {
                message=L"接管失败，请确认助手状态和窗口焦点";release();
            }
        }
        return 0;
    case RETRY:
        ready=false;stats.clear();release();
        if(full) act(FULL);
        return 0;
    case DONE:
        ready=false;
        input.release(nullptr);
        session.reset();
        stats.clear();
        if(closing) DestroyWindow(h);
        else {
            if(full) act(FULL);
            if(message==L"正在断开…") message=L"已断开";
            EnableWindow(buttons[0],TRUE);
            InvalidateRect(canvas,nullptr,TRUE);
            refresh();
        }
        return 0;
    case WM_TIMER:
        if(ready) {
            auto now=GetTickCount64();
            auto elapsed=now-lastTick;
            if(elapsed<1000) break;
            lastTick=now;
            auto rate=[&](int n){return std::to_wstring((n*1000+elapsed/2)/elapsed);};
            stats=L"解码 "+rate(session->decoded.exchange(0))+L"   提交 "+rate(session->submitted.exchange(0))+L" FPS";
            static int samples=0;
            if(samples++%10==0) logLine(stats);
            if(!full) {
                RECT foot;GetClientRect(h,&foot);foot.top=foot.bottom-chrome::px(chrome::bottom);
                InvalidateRect(h,&foot,FALSE);
            }
        }
        return 0;
    case WM_CLOSE:
        if(session) {
            closing=true;ready=false;release();session->stop();
        } else DestroyWindow(h);
        return 0;
    case WM_DESTROY: PostQuitMessage(0);return 0;
    }
    return DefWindowProc(h,msg,w,l);
}
}

int WINAPI wWinMain(HINSTANCE inst,HINSTANCE,LPWSTR args,int show) {
    WSADATA ws;
    if(WSAStartup(MAKEWORD(2,2),&ws)) return 1;
    SetProcessDPIAware();
    Gdiplus::GdiplusStartupInput gdip;
    ULONG_PTR token;
    if(Gdiplus::GdiplusStartup(&token,&gdip,nullptr)!=Gdiplus::Ok) return 1;
    HDC screen=GetDC(nullptr);
    chrome::scale=GetDeviceCaps(screen,LOGPIXELSX)/96.f;
    ReleaseDC(nullptr,screen);
    chrome::emblem=(HICON)LoadImage(inst,MAKEINTRESOURCE(1),IMAGE_ICON,128,128,LR_SHARED);
    WNDCLASS wc{};
    wc.hIcon=LoadIcon(inst,MAKEINTRESOURCE(1));
    wc.hInstance=inst;wc.lpfnWndProc=proc;wc.lpszClassName=L"VoidRelayNative";
    wc.hCursor=LoadCursor(nullptr,IDC_ARROW);
    RegisterClass(&wc);
    window=CreateWindow(wc.lpszClassName,L"虚空中继    /    VOID RELAY",WS_OVERLAPPEDWINDOW|WS_CLIPCHILDREN,
        CW_USEDEFAULT,CW_USEDEFAULT,1296,759+chrome::px(chrome::top)+chrome::px(chrome::bottom),nullptr,nullptr,inst,nullptr);
    if(!window) return 1;
    BOOL dark=TRUE;
    COLORREF caption=RGB(17,24,30);
    DwmSetWindowAttribute(window,20,&dark,sizeof dark);
    DwmSetWindowAttribute(window,35,&caption,sizeof caption);
    SendMessage(window,WM_SETICON,ICON_SMALL,(LPARAM)LoadImage(inst,MAKEINTRESOURCE(1),IMAGE_ICON,16,16,LR_SHARED));
    for(int i=0;i<5;i++) buttons[i]=CreateWindow(L"BUTTON",L"",WS_CHILD|WS_VISIBLE|BS_OWNERDRAW,
        0,0,1,1,window,(HMENU)(INT_PTR)(i+1),inst,nullptr);
    for(auto b:buttons) SetWindowSubclass(b,chrome::hover,1,0);
    SetWindowText(buttons[4],L"全屏  F11");
    canvas=CreateWindow(L"STATIC",L"",WS_CHILD|WS_VISIBLE|SS_BLACKRECT|SS_NOTIFY,0,0,1,1,window,nullptr,inst,nullptr);
    refresh();
    SendMessage(window,WM_SIZE,0,0);
    ShowWindow(window,show);
    SetTimer(window,1,250,nullptr);
    if(wcsstr(args,L"--connect")) act(CONNECT);
    MSG msg;
    while(GetMessage(&msg,nullptr,0,0)>0) {
        bool down=msg.message==WM_KEYDOWN || msg.message==WM_SYSKEYDOWN;
        if(down || msg.message==WM_KEYUP || msg.message==WM_SYSKEYUP) {
            bool repeat=down && (msg.lParam&(1L<<30));
            if(msg.wParam==VK_F10 || msg.wParam==VK_F11) {
                if(down && !repeat) act(msg.wParam==VK_F10?TAKE:FULL);
                continue;
            }
            if(input.active && !(msg.message==WM_SYSKEYDOWN && msg.wParam==VK_F4)) {
                int code=androidKey((int)msg.wParam,msg.lParam);
                if(code && !repeat) session->push('K',code,!down);
                continue;
            }
        }
        TranslateMessage(&msg);DispatchMessage(&msg);
    }
    Gdiplus::GdiplusShutdown(token);
    WSACleanup();
    return 0;
}
