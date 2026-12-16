@echo off
setlocal
cd /d "%~dp0"
echo MyMusic app - push to GitHub for APK build
echo.
where git >nul 2>nul
if errorlevel 1 (
  echo Git is not installed. Install Git for Windows from https://git-scm.com/download/win then run this again.
  pause
  exit /b 1
)
if not exist ".git" git init
git config user.name "509djrich"
git config user.email "509djrich@users.noreply.github.com"
git add .
git commit -m "MyMusic app"
git branch -M main
git remote remove origin 2>nul
git remote add origin https://github.com/509djrich/musicwave.git
echo.
echo Pushing to https://github.com/509djrich/musicwave.git
echo A browser sign-in may pop up - approve it.
git push -u --force origin main
if errorlevel 1 (
  echo.
  echo Push failed. Screenshot this window and send it.
  pause
  exit /b 1
)
echo.
echo Done. Open github.com/509djrich/musicwave Actions tab - APK build runs automatically.
pause
