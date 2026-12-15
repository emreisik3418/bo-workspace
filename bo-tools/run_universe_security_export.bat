@echo off
rem Universe ve universe klasorlerinin User Security bilgisini CSVye doker (SADECE OKUR).
rem Kullanim:
rem   run_universe_security_export.bat [--env HOST:6400] [--folder /Universes/AKBANK] [--no-folders] [--explicit-only]
rem Cikti: work\reports\universe_security_export_<zaman>.csv
rem Cikis kodu: 0 basarili, 1 bazi nesneler okunamadi, 2 hata.
setlocal
set BO=C:\Program Files (x86)\SAP BusinessObjects\SAP BusinessObjects Enterprise XI 4.0
set APP=C:\batchs\BusinessObjects\BOTOOLS
set CP=%APP%\lib\bo-tools.jar;%BO%\SL SDK\java\sl_sdk.jar;%APP%\lib\axis\*;%APP%\lib\oracle\*;%APP%\lib\json\*

if not exist "%APP%\work" mkdir "%APP%\work"
cd /d "%APP%\work"

"%BO%\win64_x64\sapjvm\bin\java.exe" -Xmx2g ^
  -Djava.library.path="%BO%\win64_x64" ^
  -Dbusinessobjects.connectivity.directory="%BO%\dataAccess\connectionServer" ^
  -cp "%CP%" com.akbank.analytics.applications.bo.universesecurity.UniverseSecurityExportApp "%APP%\config\credentials.json" %*

exit /b %ERRORLEVEL%
