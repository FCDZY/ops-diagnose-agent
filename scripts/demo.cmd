@echo off
rem ==========================================================================
rem  运维诊断 Agent 微服务系统 —— 演示脚本包装器（Windows 批处理）
rem
rem  为什么需要这个文件？
rem    1) Windows 默认执行策略禁止运行 .ps1，用 -ExecutionPolicy Bypass 绕过，
rem       使用者不需要去改系统设置，双击就能跑；
rem    2) Windows 控制台默认代码页是 GBK(936)，而脚本输出 UTF-8 中文，
rem       这里切到 65001 避免乱码；
rem    3) 面试演示时双击运行比敲一长串命令更从容。
rem
rem  用法（参数会原样透传给 demo.ps1）：
rem    双击本文件                          -> 快速模式 + 真实大模型
rem    demo.cmd -Llm mock                  -> 零成本排练（Mock 大模型）
rem    demo.cmd -Llm skip                  -> 不调用大模型，只看网关/工具链路
rem    demo.cmd -Mode full                 -> 完整微服务形态（需要 Docker）
rem    demo.cmd -KeepRunning               -> 演示完不停止服务
rem    demo.cmd -Stop                      -> 停止服务
rem ==========================================================================

chcp 65001 >nul
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0demo.ps1" %*

echo.
pause
