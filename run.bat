@echo off
setlocal
pushd "%~dp0"
call kotlin.bat run --jvm-args="--enable-native-access=ALL-UNNAMED" %*
set "run_status=%errorlevel%"
popd
exit /b %run_status%
