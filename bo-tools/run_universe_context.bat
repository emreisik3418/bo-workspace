@echo off
rem UNX universe'lerin context dokumu (SADECE OKUR, universe kaydedilmez).
rem Kullanim:
rem   run_universe_context.bat [--env HOST:6400] [--folder /Universes/AKBANK] [--universe metin] [--joins]
rem Cikti: work\reports\universe_context_unx_<zaman>.csv
rem Cikis kodu: 0 basarili, 1 bazi universe'ler okunamadi, 2 hata.
setlocal
set BO=C:\Program Files (x86)\SAP BusinessObjects\SAP BusinessObjects Enterprise XI 4.0
set APP=C:\batchs\BusinessObjects\BOTOOLS
set CP=%APP%\lib\bo-tools.jar;%BO%\SL SDK\java\sl_sdk.jar;%APP%\lib\axis\*;%APP%\lib\oracle\*;%APP%\lib\json\*
rem cs_jni.dll'in bagimli DLL'leri PATH'ten aranir (yoksa "Specified RDBMS is invalid")
set PATH=%BO%\win64_x64;%BO%\win64_x64\sapjvm\bin;%PATH%

if not exist "%APP%\work" mkdir "%APP%\work"
cd /d "%APP%\work"

"%BO%\win64_x64\sapjvm\bin\java.exe" -Xmx2g ^
  -Djava.library.path="%BO%\win64_x64" ^
  -Dbusinessobjects.connectivity.directory="%BO%\dataAccess\connectionServer" ^
  -cp "%CP%" com.akbank.analytics.applications.bo.universecontext.UniverseContextApp "%APP%\config\credentials.json" %*

exit /b %ERRORLEVEL%
