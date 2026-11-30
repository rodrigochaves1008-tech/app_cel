' Abre o ligar_recebedor.bat sem janela (use este para ligar à mão ou na inicialização do Windows)
Set f = CreateObject("Scripting.FileSystemObject")
CreateObject("WScript.Shell").Run """" & f.GetParentFolderName(WScript.ScriptFullName) & "\ligar_recebedor.bat""", 0, False
