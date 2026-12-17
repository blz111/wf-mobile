#pragma once
// Win32 window chrome only. The swap chain owns the entire child window.
namespace chrome {
using namespace Gdiplus;
constexpr DWORD bg=0xff11181e, edge=0xff29363e, text=0xffe2ebef, muted=0xff9bafb9,
                teal=0xff85e2d7, gold=0xffdfbf8e;
constexpr int top=58,bottom=34;
float scale=1;
int px(int n){return int(n*scale+0.5f);}
HICON emblem;
HWND hot;

void label(Graphics& g,const wstring& s,float x,float y,float width,DWORD color=text,
           float size=14,StringAlignment align=StringAlignmentNear,bool bold=false) {
    Font f(L"Microsoft YaHei UI",size,bold?FontStyleBold:FontStyleRegular,UnitPixel);
    SolidBrush brush(color);
    StringFormat fmt;
    fmt.SetAlignment(align);
    fmt.SetLineAlignment(StringAlignmentCenter);
    fmt.SetFormatFlags(StringFormatFlagsNoWrap);
    fmt.SetTrimming(StringTrimmingEllipsisCharacter);
    g.DrawString(s.c_str(),-1,&f,RectF(x,y-18,width,36),&fmt,&brush);
}
void box(Graphics& g,float x,float y,float w,float h,float r,DWORD fill,DWORD border) {
    GraphicsPath path;
    float d=r*2;
    path.AddArc(x,y,d,d,180,90);path.AddArc(x+w-d,y,d,d,270,90);
    path.AddArc(x+w-d,y+h-d,d,d,0,90);path.AddArc(x,y+h-d,d,d,90,90);
    path.CloseFigure();
    SolidBrush b(fill);Pen p(border);
    g.FillPath(&b,&path);g.DrawPath(&p,&path);
}
void icon(Graphics& g,int id,float x,float y,DWORD c) {
    Pen pen(c,1.55f);
    pen.SetLineCap(LineCapRound,LineCapRound,DashCapFlat);
    auto line=[&](float a,float b,float d,float e){g.DrawLine(&pen,x+a,y+b,x+d,y+e);};
    switch(id) {
    case CONNECT:
        g.DrawArc(&pen,x-7,y-7,14.f,14.f,-54.f,288.f);
        line(0,-9,0,-1);break;
    case TAKE:
        g.DrawRectangle(&pen,x-9,y-6,18.f,12.f);
        for(int i=-6;i<=6;i+=3) for(int j=-3;j<=0;j+=3) line(float(i),float(j),i+.2f,float(j));
        line(-4,3,4,3);break;
    case FULL:
        for(int i:{-1,1}) for(int j:{-1,1}) {
            line(i*3.f,j*7.f,i*8.f,j*7.f);line(i*8.f,j*7.f,i*8.f,j*2.f);
        } break;
    case MODE:
        g.DrawRectangle(&pen,x-8,y-6,16.f,10.f);line(0,4,0,7);line(-4,7,4,7);break;
    case RATE:
        g.DrawArc(&pen,x-8,y-7,16.f,16.f,145.f,250.f);
        line(0,1,4,-3);line(-5,6,5,6);break;
    default:
        line(-9,1,-5,1);line(-5,1,-2,-6);line(-2,-6,2,6);line(2,6,5,0);line(5,0,9,0);
    }
}
template<class Paint> void buffer(HDC target,int y,int width,int height,Paint paint) {
    RECT area{0,y,width,y+height};
    if(width<=0 || height<=0 || !RectVisible(target,&area)) return;
    HDC mem=CreateCompatibleDC(target);
    auto bitmap=CreateCompatibleBitmap(target,width,height);
    auto old=SelectObject(mem,bitmap);
    {
        Graphics g(mem);
        g.Clear(Color(bg));
        g.SetSmoothingMode(SmoothingModeAntiAlias);
        g.SetTextRenderingHint(TextRenderingHintClearTypeGridFit);
        g.ScaleTransform(scale,scale);
        paint(g,width/scale,height/scale);
    }
    BitBlt(target,0,y,width,height,mem,0,0,SRCCOPY);
    SelectObject(mem,old);DeleteObject(bitmap);DeleteDC(mem);
}
LRESULT CALLBACK hover(HWND h,UINT msg,WPARAM w,LPARAM l,UINT_PTR,DWORD_PTR) {
    if(msg==WM_MOUSEMOVE && hot!=h) {
        hot=h;
        TRACKMOUSEEVENT track{sizeof track,TME_LEAVE,h,0};
        TrackMouseEvent(&track);InvalidateRect(h,nullptr,FALSE);
    } else if(msg==WM_MOUSELEAVE) {
        if(hot==h) hot=nullptr;
        InvalidateRect(h,nullptr,FALSE);
    } else if(msg==WM_SETCURSOR && IsWindowEnabled(h)) {
        SetCursor(LoadCursor(nullptr,IDC_HAND));return TRUE;
    }
    return DefSubclassProc(h,msg,w,l);
}
void button(DRAWITEMSTRUCT& d,bool connected,bool requested,bool direct,int fps) {
    int id=d.CtlID;
    bool disabled=d.itemState&ODS_DISABLED,over=hot==d.hwndItem&&!disabled;
    bool primary=!disabled && ((id==CONNECT && !connected)||id==TAKE);
    bool setting=id==MODE||id==RATE;
    DWORD surface=primary?(requested?gold:over?0xffacf4e9:teal):
        over?0xff293943:disabled?bg:0xff1a252e;
    if(d.itemState&ODS_SELECTED) surface=primary?0xff63bbae:0xff344752;
    DWORD ink=primary?0xff0c2528:disabled?(setting?muted:0xff627580):text;
    buffer(d.hDC,0,d.rcItem.right,d.rcItem.bottom,[&](Graphics& g,float w,float h){
        if(!disabled) box(g,.5f,.5f,w-1,h-1,8,surface,primary?surface:over?0xff526975:0xff32414b);
        auto title=id==CONNECT?(connected?L"断开":L"连接"):id==TAKE?(requested?L"释放键鼠":L"接管键鼠"):
            id==MODE?(direct?L"直连模式":L"兼容模式"):id==RATE?(fps==60?L"60 FPS":L"30 FPS"):L"全屏";
        icon(g,id,21,h/2,ink);
        label(g,title,37,h/2,w-38,ink,14,StringAlignmentNear,primary);
        if(id==TAKE||id==FULL) {
            box(g,w-44,h/2-10,34,20,4,primary?0x18000000:0x22000000,primary?0x44000000:0xff43535d);
            label(g,id==TAKE?L"F10":L"F11",w-44,h/2,34,ink,11,StringAlignmentCenter,true);
        } else if(setting&&!disabled) {
            Pen p(muted,1.4f);
            g.DrawLine(&p,w-21,h/2-2,w-17,h/2+2);g.DrawLine(&p,w-17,h/2+2,w-13,h/2-2);
        }
    });
}
void paint(HDC dc,int width,int height,bool ready,bool pending,const wstring& message,const wstring& stats) {
    buffer(dc,0,width,px(top),[&](Graphics& g,float w,float h){
        DWORD c=ready?teal:pending?gold:muted;
        SolidBrush glow((c&0xffffff)|0x21000000),dot(c);
        g.FillEllipse(&glow,18.f,h/2-8,16.f,16.f);
        g.FillEllipse(&dot,22.f,h/2-4,8.f,8.f);
        label(g,ready?L"已连接":pending?L"连接中":L"未连接",43,h/2,62,c,15,StringAlignmentNear,true);
        Pen p(edge);
        g.DrawLine(&p,114.f,17.f,114.f,h-17);
        g.DrawLine(&p,0.f,h-1,w,h-1);
    });
    if(!pending) buffer(dc,px(top),width,height-px(top)-px(bottom),[&](Graphics& g,float w,float h){
        float x=w/2,y=h/2-40;
        LinearGradientBrush b(PointF(0,0),PointF(0,h),Color(0xff101e25),Color(0xff090e15));
        g.FillRectangle(&b,0.f,0.f,w,h);
        Pen p(0xff263e47),a(gold,1.4f);
        for(int r:{64,73}) g.DrawEllipse(&p,x-r,y-r,float(2*r),float(2*r));
        for(int sign:{-1,1}) {
            g.DrawLine(&p,x+sign*73,y,x+sign*196,y);
            g.DrawLine(&a,x+sign*87,y,x+sign*101,y);
        }
        auto hdc=g.GetHDC();
        DrawIconEx(hdc,px(int(x)-49),px(int(y)-49),emblem,px(98),px(98),0,nullptr,DI_NORMAL);
        g.ReleaseHDC(hdc);
        label(g,L"虚空中继",0,y+112,w,text,23,StringAlignmentCenter,true);
        label(g,L"通过 USB 连接手机，在助手中启动游戏后点击「连接」",0,y+151,w,muted,14,StringAlignmentCenter);
    });
    buffer(dc,height-px(bottom),width,px(bottom),[&](Graphics& g,float w,float h){
        Pen p(edge);g.DrawLine(&p,0.f,0.f,w,0.f);
        label(g,message,18,h/2,w-242,muted,12.5f);
        if(!stats.empty()) {
            icon(g,0,w-204,h/2,teal);
            label(g,stats,w-188,h/2,170,teal,13,StringAlignmentFar);
        } else label(g,L"USB   /   WINDOWS",w-180,h/2,162,muted,11,StringAlignmentFar);
    });
}
}
