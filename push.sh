#!/data/data/com.termux/files/usr/bin/bash
if [ -z "$1" ]; then
  echo "Usage: bash push.sh https://github.com/YOUR_USERNAME/YOUR_REPO.git"
  exit 1
fi

REPO_URL="$1"
git init
git branch -M main
git add .
git commit -m "Intercom v3.4: Music Share + Auto-Duck + GPS Auto-Adjust + Auto-Heal + Offline Voice Commands"
git remote remove origin 2>/dev/null || true
git remote add origin "$REPO_URL"
git push -u origin main --force
echo ""
echo "Done! GitHub Actions me 4-5 min me Intercom-v3.4.apk ready milega."
