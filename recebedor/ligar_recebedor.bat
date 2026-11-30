@echo off
rem Liga o recebedor das listas do celular (porta 5002), escondido e com prioridade baixa.
rem Se ele cair, volta sozinho em 15 s. Se já estiver ligado, não liga outro.
cd /d "%~dp0"
:volta
netstat -ano | find ":5002 " | find "LISTENING" >nul && exit /b 0
start "" /wait /belownormal "C:\Users\Usuario\AppData\Local\Python\pythoncore-3.14-64\pythonw.exe" recebedor.py
timeout /t 15 /nobreak >nul
goto volta
