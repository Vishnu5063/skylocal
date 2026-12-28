@echo off
title SkyLocal Floating Skydive Overlay
cd /d "%~dp0\desktop"
if not exist "node_modules" (
  echo Installing Electron overlay dependencies...
  call npm install
)
echo Launching compact Skydive Floating Capsule + Transparent Screen Overlay...
npm start
