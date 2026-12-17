#pragma once
inline int androidKey(int vk,LPARAM data) {
    bool ext=(data & (1<<24))!=0;
    if(vk==VK_SHIFT) return ((data>>16)&255)==0x36?60:59;
    if(vk==VK_CONTROL) return ext?114:113;
    if(vk==VK_MENU) return ext?58:57;
    if(vk==VK_RETURN) return ext?160:66;
    if(vk>='A' && vk<='Z') return 29+vk-'A';
    if(vk>='0' && vk<='9') return 7+vk-'0';
    if(vk>=VK_NUMPAD0 && vk<=VK_NUMPAD9) return 144+vk-VK_NUMPAD0;
    if(vk>=VK_F1 && vk<=VK_F12) return 131+vk-VK_F1;
    static const int table[][2]={
        {8,67},{9,61},{19,121},{20,115},{27,111},{32,62},{33,92},{34,93},{35,123},{36,122},
        {37,21},{38,19},{39,22},{40,20},{44,120},{45,124},{46,112},{91,117},{92,118},
        {106,155},{107,157},{109,156},{110,158},{111,154},{144,143},{145,116},
        {186,74},{187,70},{188,55},{189,69},{190,56},{191,76},{192,68},{219,71},{220,73},{221,72},{222,75}
    };
    for(auto& p:table) if(vk==p[0]) return p[1];
    return 0;
}

struct Input {
    bool active=false,requested=false;
    int generation=0;
    POINT previous{};
    void center(HWND view) {
        RECT r{};
        GetWindowRect(view,&r);
        LONG x=(r.left+r.right)/2, y=(r.top+r.bottom)/2;
        RECT clip{x,y,x+1,y+1};
        ClipCursor(&clip);
    }
    bool take(HWND window,HWND view) {
        RAWINPUTDEVICE dev{1,2,RIDEV_NOLEGACY,window};
        if(!RegisterRawInputDevices(&dev,1,sizeof dev)) return false;
        active=true;
        SetFocus(window);
        GetCursorPos(&previous);
        SetCursor(nullptr);
        center(view);
        return true;
    }
    void release(Session* s) {
        if(requested && s) s->push('E');
        requested=false;
        ++generation;
        if(active) {
            active=false;
            RAWINPUTDEVICE dev{1,2,RIDEV_REMOVE,nullptr};
            RegisterRawInputDevices(&dev,1,sizeof dev);
            ClipCursor(nullptr);
            SetCursorPos(previous.x,previous.y);
            SetCursor(LoadCursor(nullptr,IDC_ARROW));
        }
    }
    void mouse(Session& s,LPARAM l) {
        RAWINPUT raw{};
        UINT n=sizeof raw;
        if(GetRawInputData((HRAWINPUT)l,RID_INPUT,&raw,&n,sizeof(RAWINPUTHEADER))!=sizeof raw ||
           raw.header.dwType!=RIM_TYPEMOUSE) return;
        auto& m=raw.data.mouse;
        if(!(m.usFlags&MOUSE_MOVE_ABSOLUTE) && (m.lLastX||m.lLastY)) s.push('M',m.lLastX,m.lLastY);
        for(int i=0;i<5;++i) {
            if(m.usButtonFlags&(1<<(2*i))) s.push('B',1<<i,11);
            if(m.usButtonFlags&(2<<(2*i))) s.push('B',1<<i,12);
        }
        if(m.usButtonFlags&RI_MOUSE_WHEEL) s.push('W',0,(SHORT)m.usButtonData);
        if(m.usButtonFlags&RI_MOUSE_HWHEEL) s.push('W',(SHORT)m.usButtonData,0);
    }
};
