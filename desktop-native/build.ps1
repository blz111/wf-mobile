param(
    [string]$Toolchain = $env:WF_MSVC_ROOT,
    [string]$DllDir = "$PSScriptRoot\..\desktop\.venv\Lib\site-packages\av.libs"
)
$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot
if ($Toolchain) {
    $env:PATH = "$Toolchain\VC\bin;$Toolchain\SDK\bin;$env:PATH"
    $env:INCLUDE = "$Toolchain\VC\include;$Toolchain\SDK\include\shared;$Toolchain\SDK\include\um;$Toolchain\SDK\include\ucrt"
    $env:LIB = "$Toolchain\VC\lib;$Toolchain\SDK\lib"
}
if (!(Get-Command cl.exe -ErrorAction SilentlyContinue)) { throw 'Use an x64 Native Tools Command Prompt for VS.' }
New-Item -ItemType Directory -Force build, build\bin | Out-Null
$headers = 'build\ffmpeg-7.1.1'
if (!(Test-Path "$headers\libavcodec\avcodec.h")) {
    curl.exe -fSL https://ffmpeg.org/releases/ffmpeg-7.1.1.tar.xz -o build\ffmpeg.tar.xz
    if ($LASTEXITCODE -or (Get-FileHash build\ffmpeg.tar.xz).Hash -ne '733984395E0DBBE5C046ABDA2DC49A5544E7E0E1E2366BBA849222AE9E3A03B1') { throw 'FFmpeg header download failed' }
    tar.exe -xf build\ffmpeg.tar.xz -C build ffmpeg-7.1.1/libavutil ffmpeg-7.1.1/libavcodec
    if ($LASTEXITCODE) { throw 'Header extraction failed' }
}
@('#define AV_HAVE_BIGENDIAN 0', '#define AV_HAVE_FAST_UNALIGNED 1') | Set-Content "$headers\libavutil\avconfig.h" -Encoding ascii
if (!(Test-Path $DllDir)) {
    $DllDir = "$PSScriptRoot\build\deps\av.libs"
    if (!(Test-Path $DllDir)) {
        py -3.12 -m pip install --no-deps --only-binary=:all: --target build\deps av==14.2.0
        if ($LASTEXITCODE) { throw 'Missing FFmpeg DLLs' }
    }
}
# Use the ABI-matched FFmpeg shared libraries, no Python runtime or extension modules.
$symbols = @{
    'avutil-59' = 'av_buffer_unref av_buffer_ref av_hwdevice_ctx_create av_frame_alloc av_frame_free av_frame_unref av_frame_clone av_strerror av_log_set_level'
    'avcodec-61' = 'avcodec_find_decoder avcodec_alloc_context3 avcodec_open2 avcodec_send_packet avcodec_receive_frame avcodec_free_context av_packet_alloc av_packet_free av_new_packet av_packet_unref'
}
foreach ($key in $symbols.Keys) {
    $dll = @(Get-ChildItem "$DllDir\$key*.dll")
    if ($dll.Count -ne 1) { throw "Expected one $key DLL in $DllDir" }
    @("LIBRARY $($dll[0].Name)", 'EXPORTS') + $symbols[$key].Split(' ') | Set-Content "build\$key.def" -Encoding ascii
    lib.exe /nologo /machine:x64 "/def:build\$key.def" "/out:build\$key.lib"
    if ($LASTEXITCODE) { throw 'Import library failed' }
}
rc.exe /nologo /fobuild\relay.res relay.rc
if ($LASTEXITCODE) { throw "Icon build failed" }
cl.exe /nologo /std:c++17 /EHsc /utf-8 /W3 /MT /O2 /DUNICODE /D_UNICODE "/I$headers" main.cpp /Fobuild\main.obj /Febuild\bin\VoidRelay.exe /link /SUBSYSTEM:WINDOWS build\avcodec-61.lib build\avutil-59.lib d3d11.lib dxgi.lib dxguid.lib ws2_32.lib user32.lib gdi32.lib shell32.lib comctl32.lib gdiplus.lib dwmapi.lib build\relay.res
if ($LASTEXITCODE) { throw 'Build failed' }
Get-ChildItem "$DllDir\*.dll" | Where-Object { $_.Name -notmatch '^(avfilter|avformat|avdevice|postproc|swscale)-' } | Copy-Item -Destination build\bin -Force
Write-Host "Built $PSScriptRoot\build\bin\VoidRelay.exe"
