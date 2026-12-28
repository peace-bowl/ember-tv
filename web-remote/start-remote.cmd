@echo off
title Hearth Remote
cd /d "%~dp0"
start "" "http://localhost:3847"
node server/index.js
pause
