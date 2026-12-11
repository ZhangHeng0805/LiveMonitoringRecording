@echo off
chcp 936 >nul
title 获取快手登录信息
cd /d "%~dp0"
if not exist "jre\bin\java.exe" (
  echo [错误] 未找到 jre\bin\java.exe，请确认是在解压后的目录里运行。
  pause
  exit /b 1
)
set "JAR="
for %%f in ("lib\live-monitor-record-*.jar") do if exist "%%~f" set "JAR=%%~f"
if not exist "%JAR%" (
  echo [错误] 未找到 lib\live-monitor-record-*.jar，请确认程序文件完整。
  pause
  exit /b 1
)
if not exist "cookie" mkdir cookie
if not exist "%LOCALAPPDATA%\ms-playwright\chromium-*" (
  echo [提示] 你还没有安装监听浏览器，请先双击「安装监听浏览器.bat」安装后再运行本脚本。
  pause
  exit /b 1
)
rem 跳过浏览器下载，避免 Playwright 首次启动时长时间无响应
set "PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1"

echo ==================================================
echo   获取快手登录信息（扫码登录）
echo   1. 会弹出一个浏览器窗口，用快手 App 扫码登录
echo   2. 登录后页面右上角出现头像即为成功，程序自动继续
echo   3. 最多等待 6 分钟，超时会自动关闭
echo   结果保存到 cookie\KuaiShou.cookie，并另存一份账号快照
echo ==================================================
echo.
pause

"jre\bin\java.exe" "-Dsun.stdout.encoding=GBK" "-Dsun.stderr.encoding=GBK" -cp "%JAR%" cn.zhangheng.lmr.tool.LoginMain KuaiShou
if errorlevel 1 (
  echo.
  echo [失败] 获取登录信息失败，请把窗口里的报错截图反馈给作者。
  pause
  exit /b 1
)
if not exist "cookie\KuaiShou.cookie" (
  echo.
  echo [提示] 没有找到 cookie\KuaiShou.cookie，登录可能没有完成。
  pause
  exit /b 1
)

echo.
echo 已保存登录信息到 cookie\KuaiShou.cookie
echo.
echo 无需修改配置：快手监听会优先使用这份登录态；要换账号重新运行本脚本即可。
pause