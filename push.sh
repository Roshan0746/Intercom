#!/data/data/com.termux/files/usr/bin/bash
# Quick push script for Termux
# Usage: bash push.sh https://github.com/YOUR_USERNAME/intercom.git

if [ -z "$1" ]; then
  echo "Usage: bash push.sh https://github.com/YOUR_USERNAME/YOUR_REPO.git"
  exit 1
fi

REPO_URL="$1"
git init
git branch -M main
git add .
git commit -m "Intercom v2.0: RNNoise AI DSP + Helmet Mic Test + New Cockpit UI"
git remote remove origin 2>/dev/null || true
git remote add origin "$REPO_URL"
git push -u origin main --force
echo ""
echo "Done! Ab GitHub repo ke 'Actions' ya 'Releases' tab me jao, 3-4 min me Intercom-v2.0.apk ready milega."
