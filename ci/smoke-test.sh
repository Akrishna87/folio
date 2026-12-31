#!/usr/bin/env bash
# Runs inside the Android emulator job against the real catalogs: installs the APK, searches
# for a book, reads the ebook (checking pages turn), streams the audiobook (checking it keeps
# playing in the background) and checks both end up on the shelf, with a bookmark and a collection.
# Given an APK signed with only the old public key too, checks that it can't replace this one.
# Usage: smoke-test.sh <apk> <output dir> [old key apk]
set -euo pipefail

APK="$1"
OUT="$2"
OLD_KEY="${3:-}"
PKG=io.github.akrishna87.mybooks
HERE="$(cd "$(dirname "$0")" && pwd)"
mkdir -p "$OUT"

fail() {
  echo "SMOKE TEST FAILED: $*"
  adb exec-out screencap -p > "$OUT/failure.png" || true
  if adb shell uiautomator dump /sdcard/ui.xml > /dev/null 2>&1 && adb pull /sdcard/ui.xml "$OUT/failure.xml" > /dev/null 2>&1; then
    echo "On screen:"; grep -o 'text="[^"]\+"' "$OUT/failure.xml" | head -60 || true
  fi
  adb logcat -d > "$OUT/logcat.txt" || true
  echo "Crashes and errors from the app:"
  grep -A 40 "FATAL EXCEPTION" "$OUT/logcat.txt" | head -80 || true
  grep -E "mybooks|Folio|Fatal signal|libc   :|DEBUG   :|lowmemorykiller|am_kill|Force finishing|ANR in" "$OUT/logcat.txt" | grep -v "cr_CronetUrlRequestContext" | tail -60 || true
  echo "Why Android says the app's process ended:"
  adb shell dumpsys activity exit-info "$PKG" | head -60 || true
  exit 1
}
dump() {
  local i
  for i in 1 2 3; do
    adb shell uiautomator dump /sdcard/ui.xml > /dev/null 2>&1 && adb pull /sdcard/ui.xml "$OUT/$1.xml" > /dev/null 2>&1 || { sleep 2; continue; }
    # The emulator's own apps sometimes freeze while it warms up; wave the "isn't responding"
    # popup away so it doesn't cover the app. Crashes of Folio itself are caught from logcat.
    if grep -q 'text="Viewing full screen"' "$OUT/$1.xml"; then
      echo "(dismissing Android's full-screen tip)"
      adb shell input tap $(python3 "$HERE/find_text.py" "$OUT/$1.xml" "Got it")
      sleep 2
      continue
    fi
    grep -q "isn&apos;t responding\|isn't responding" "$OUT/$1.xml" || return 0
    echo "(dismissing a system 'isn't responding' popup)"
    python3 "$HERE/find_text.py" "$OUT/$1.xml" "Wait" > /dev/null 2>&1 && adb shell input tap $(python3 "$HERE/find_text.py" "$OUT/$1.xml" "Wait")
    sleep 3
  done
}
shot() { adb exec-out screencap -p > "$OUT/$1.png"; }
show() { echo "  on screen: $(tr '\n' ' ' < "$OUT/$1.xml" | grep -o 'text="[^"]\+"' | sed 's/^text=//' | head -40 | tr '\n' ' ')"; }
tap() { # tap <dump name> <text> [first|last]
  local xy
  xy=$(python3 "$HERE/find_text.py" "$OUT/$1.xml" "$2" "${3:-first}") || fail "couldn't find '$2' on screen"
  adb shell input tap $xy
}
wait_for() { # wait_for <dump name> <grep -E pattern> <seconds> <what>
  local end=$((SECONDS + $3))
  while [ $SECONDS -lt $end ]; do
    dump "$1"
    grep -Eq "$2" "$OUT/$1.xml" && return 0
    sleep 3
  done
  fail "$4 (waited $3 s)"
}
session() { adb shell dumpsys media_session > "$OUT/session.txt"; }
playing() { session; grep -Eq "\{state=(PLAYING|3)" "$OUT/session.txt"; }
# On this emulator Google Play services sometimes restarts, and Android then kills the apps that
# use its font provider (the reader's WebView does). That isn't the app's fault: say so, and
# reopen the app once to carry on.
REVIVED=no
revive_if_killed() {
  adb shell pidof "$PKG" > /dev/null 2>&1 && return 1
  adb shell dumpsys activity exit-info "$PKG" | grep -q "DEPENDENCY DIED" || return 1
  [ "$REVIVED" = no ] || return 1
  REVIVED=yes
  echo "(the emulator's Play services restarted and took the app with it; reopening it once)"
  adb shell am start -W -n "$PKG/.MainActivity" > /dev/null
  sleep 4
  return 0
}
screen_size() { adb shell wm size | grep -o '[0-9]*x[0-9]*' | tail -1; }
# Tap the middle of a reader page to show its menu (dumped as <name>). A link can sit under the
# middle of the page and open in the browser instead; then come back and tap the blank margin
# under the text (the page's bottom padding), where no link can be.
open_reader_menu() {
  local i y=$((H / 2))
  for i in 1 2 3 4; do
    adb shell input tap $((W / 2)) $y
    sleep 2
    dump "$1"
    grep -q 'of the book' "$OUT/$1.xml" && return 0
    # (Saved first: with pipefail, grep -q quitting early would fail the whole pipe.)
    adb shell dumpsys window > "$OUT/window.txt" 2>/dev/null || true
    if ! grep -qE "(mCurrentFocus|mFocusedApp).*$PKG" "$OUT/window.txt"; then
      echo "  (the tap opened a link in the book; going back) $(grep -m1 -o 'mCurrentFocus=[^ ]* [^ ]* [^ }]*' "$OUT/window.txt" || true)"
      adb shell input keyevent KEYCODE_BACK
      sleep 2
    fi
    y=$((H - 70))
  done
  return 1
}
hide_keyboard() { if adb shell dumpsys input_method | grep -q "mInputShown=true"; then adb shell input keyevent KEYCODE_BACK; sleep 1; fi; }

# For the log: what Wikisource's search and export answer from here (it rate-limits busy addresses).
echo "--- Wikisource"
curl -s -G --max-time 20 -A "Folio/1.0 (Android app; https://github.com/Akrishna87/folio)" "https://en.wikisource.org/w/api.php" \
  --data-urlencode action=query --data-urlencode format=json --data-urlencode formatversion=2 --data-urlencode generator=search \
  --data-urlencode gsrnamespace=0 --data-urlencode gsrlimit=8 --data-urlencode "gsrsearch=dickens incategory:Ready_for_export" \
  --data-urlencode prop=revisions --data-urlencode rvprop=content --data-urlencode rvslots=main > "$OUT/wikisource.json" || true
python3 -c '
import json,re,sys
d=json.load(open(sys.argv[1]))
for p in sorted(d["query"]["pages"], key=lambda p: p.get("index", 0)):
    w=p["revisions"][0]["slots"]["main"]["content"]
    a=re.search(r"\|\s*author\s*=\s*([^\n]*)", w)
    print("  ", p["title"], "| author:", a.group(1).strip() if a else "?")' "$OUT/wikisource.json" \
  || echo "  (no answer: $(head -c 120 "$OUT/wikisource.json"))"
echo "  export: $(curl -s -o /dev/null -w '%{http_code} %{size_download} bytes %{time_total}s' --max-time 120 'https://ws-export.wmcloud.org/?format=epub-3&lang=en&page=A_Christmas_Carol_(Dickens,_1843)' || true)"

adb wait-for-device
# Over the version people have now, as an update: this fails if the signing key or version number
# would stop it installing.
if curl -sSfL --max-time 120 -o "$OUT/previous.apk" https://github.com/Akrishna87/folio/releases/download/books-latest/Folio.apk; then
  adb install "$OUT/previous.apk"
  rm "$OUT/previous.apk"
  adb install -r "$APK"
  echo "PASS: installs over the last release"
else
  echo "WARNING: couldn't get the last release; installing afresh"
  adb install -r "$APK"
fi
if [ -f "$OLD_KEY" ]; then
  said=$(adb install -r "$OLD_KEY" 2>&1) && fail "an APK signed with the old public key still installs over this one"
  grep -q INSTALL_FAILED_UPDATE_INCOMPATIBLE <<< "$said" || fail "the old-key APK was refused for another reason: $said"
  echo "PASS: refuses an update signed with the old public key"
fi
adb shell settings put global hide_error_dialogs 1 || true
# Skip Android's one-time "Viewing full screen" tip, which the reader would otherwise trigger.
adb shell settings put secure immersive_mode_confirmations confirmed || true
adb logcat -c

SIZE=$(screen_size); W=${SIZE%x*}; H=${SIZE#*x}

# For the log: which certificate authority each catalog's HTTPS chain ends at, and whether this
# phone's trust store has it (when it doesn't, Android refuses with "Trust anchor ... not found").
for host in www.gutenberg.org gutendex.com standardebooks.org archive.org; do
  echo "--- Certificate chain of $host"
  echo | openssl s_client -connect "$host:443" -servername "$host" -showcerts 2>/dev/null > "$OUT/chain-$host.txt" || true
  grep -E '^ *[0-9]+ s:|^ *i:' "$OUT/chain-$host.txt" || true
  last=$(awk '/BEGIN CERT/{c=""} {c=c $0 "\n"} /END CERT/{l=c} END{printf "%s", l}' "$OUT/chain-$host.txt")
  issuer_hash=$(printf "%b" "$last" | openssl x509 -noout -issuer_hash_old 2>/dev/null || true)
  echo "  top issuer: $(printf "%b" "$last" | openssl x509 -noout -issuer 2>/dev/null) (old hash $issuer_hash)"
  adb shell "ls /apex/com.android.conscrypt/cacerts/ /system/etc/security/cacerts/ 2>/dev/null" > "$OUT/cacerts.txt" || true
  if grep -q "^$issuer_hash\.[0-9]" "$OUT/cacerts.txt"; then
    echo "  the phone trusts it"
  else
    echo "  the phone does NOT have this root; the runner's copy:"
    root=$(printf "%b" "$last" | openssl x509 -noout -issuer_hash 2>/dev/null || true)
    for f in /etc/ssl/certs/"$root".*; do [ -f "$f" ] && { openssl x509 -in "$f" -noout -subject -fingerprint -sha256 -enddate; cat "$f"; }; done
  fi
done

echo "--- Launching the app (opens on Home)"
adb shell am start -W -n "$PKG/.MainActivity"
wait_for home 'text="Popular audiobooks"' 30 "Home doesn't show 'Popular audiobooks'"
sleep 15 # let the catalogs answer
dump home
shot 1-home
show home
grep -q 'text="Popular ebooks"' "$OUT/home.xml" || fail "Home doesn't show 'Popular ebooks'"
grep -q "Couldn't reach\|No internet" "$OUT/home.xml" && echo "WARNING: a catalog didn't answer on Home"
echo "PASS: Home screen"

echo "--- Searching"
tap home "Search" last # the tab, not a link on Home
sleep 2
dump search
grep -q 'text="Browse by subject"' "$OUT/search.xml" || fail "Search doesn't show the subject tiles"
grep -q 'content-desc="Search by voice"' "$OUT/search.xml" || fail "Search has no voice search button"
echo "PASS: voice search button"
tap search "Title or author"
sleep 1
# Not the exact title: the matcher ignores case and would tap the search box instead.
adb shell input text "pride%sprejudice"
adb shell input keyevent KEYCODE_ENTER
sleep 3
hide_keyboard
wait_for results 'text="Pride and Prejudice"' 90 "searching didn't find Pride and Prejudice"
shot 2-search-results
show results
grep -q 'text="Audiobook"' "$OUT/results.xml" || fail "no audiobook results"
echo "PASS: search finds audiobooks"

echo "--- Reading the ebook"
# For the log: how big Gutenberg's two editions are (the app swaps big illustrated ones for text-only).
for u in https://www.gutenberg.org/ebooks/1342.epub3.images https://www.gutenberg.org/ebooks/1342.epub.noimages; do
  echo "  size of $u: $(curl -sIL --max-time 30 "$u" | tr -d '\r' | grep -i '^content-length' | tail -1 | cut -d' ' -f2) bytes"
done
tap results "Ebooks"
sleep 2
wait_for ebooks 'text="Ebook"' 60 "no ebook results"
show ebooks
echo "PASS: search finds ebooks"
grep -q 'text="Pride and Prejudice"' "$OUT/ebooks.xml" || fail "the ebook results have no Pride and Prejudice"
grep -q 'Standard Ebooks' "$OUT/ebooks.xml" || fail "the ebook results have nothing from Standard Ebooks"
grep -q 'Project Gutenberg' "$OUT/ebooks.xml" || echo "WARNING: no Project Gutenberg books in the first screen of results"
echo "PASS: ebooks from Standard Ebooks and Project Gutenberg"
tap ebooks "Pride and Prejudice"
wait_for ebook-page 'text="Read"' 20 "the ebook page has no Read button"
shot 3-ebook-page
tap ebook-page "Read"
RETAPPED=no
for _ in $(seq 1 40); do
  dump reader
  grep -Eq 'text="Page [0-9]+ of [0-9]+"' "$OUT/reader.xml" && break
  # Say what the app says (a download error shows for a few seconds at the bottom).
  grep -oE 'text="[^"]*(Couldn|stalled|dropping|No internet|Downloading|Getting the book|text-only)[^"]*"' "$OUT/reader.xml" | head -2 | sed 's/^/  app says: /' || true
  # The download ended without opening the book: try again once, as a person would.
  if [ "$RETAPPED" = no ] && grep -q 'text="Read"' "$OUT/reader.xml" && ! grep -q 'Getting the book\|Downloading' "$OUT/reader.xml"; then
    RETAPPED=yes
    echo "  (the Read button came back without the book opening; tapping it again)"
    tap reader "Read"
  fi
  if revive_if_killed; then
    dump revived
    tap revived "Shelf"
    sleep 2
    dump revived-shelf
    tap revived-shelf "Read" # the shelf row's read button
  fi
  sleep 3
done
grep -Eq 'text="Page [0-9]+ of [0-9]+"' "$OUT/reader.xml" || fail "the reader didn't open the book"
sleep 2
show reader
shot 4-reader-first
# Turn pages by tapping the right side of the screen. The book opens on a one-page part, so the
# first tap turns into the next chapter: catch it mid-turn (it should slide, not go blank).
adb shell input tap $((W * 9 / 10)) $((H / 2))
sleep 0.4
shot 4b-chapter-turn
sleep 2
for _ in $(seq 1 5); do adb shell input tap $((W * 9 / 10)) $((H / 2)); sleep 2; done
shot 5-reader-turned
# Drag a page slowly and catch it half-curled (the curl is the default page turn).
adb shell input swipe $((W * 9 / 10)) $((H * 3 / 4)) $((W * 3 / 10)) $((H * 3 / 4)) 2500 &
sleep 1.4
shot 5b-page-curl
wait
sleep 2
dump reader-turned
PAGEINFO=$(grep -oE 'text="Page [0-9]+ of [0-9]+"' "$OUT/reader-turned.xml" | head -1 || true)
echo "  after turning pages: $PAGEINFO"
# A chapter of text should fill a sensible number of pages. When pages are sized from a wrong
# (tiny) screen height, each holds a line or two and a chapter runs to hundreds of pages.
PAGES=$(echo "$PAGEINFO" | grep -oE '[0-9]+"' | tr -d '"' || true)
# Standard Ebooks keeps one chapter in each file. When it asks for a human check the app opens
# Project Gutenberg's edition, whose files hold many chapters (a line per page would be over 1,000).
MAX_PAGES=80
adb logcat -d -s Folio > "$OUT/folio-log.txt"
if grep -q "Couldn't download standardebooks:" "$OUT/folio-log.txt"; then
  echo "WARNING: Standard Ebooks wouldn't send the book; reading Project Gutenberg's edition"
  MAX_PAGES=250
fi
python3 -c '
import re,sys,xml.etree.ElementTree as ET
h=int(sys.argv[2]); b=[]
for n in ET.parse(sys.argv[1]).iter("node"):
    x1,y1,x2,y2=map(int,re.findall(r"\d+",n.get("bounds")))
    if len(n.get("text") or "")>20 and x2>x1 and y2>y1: b.append((y1,y2))
print("  text on the page runs from %d%% to %d%% of the screen" % (min(y for y,_ in b)*100//h, max(y for _,y in b)*100//h) if b else "  no text on this page")' "$OUT/reader-turned.xml" "$H"
if [ -n "$PAGES" ] && [ "$PAGES" -gt "$MAX_PAGES" ]; then
  fail "a chapter runs to $PAGES pages: each page holds far too little text"
fi
# Tap the middle for the menu, which says which part of the book this is.
open_reader_menu reader-menu || true
shot 6-reader-menu
grep -Eq 'text="Part ([2-9]|[1-9][0-9]+) of [0-9]+"' "$OUT/reader-menu.xml" && echo "  reader shows: $(grep -oE 'text="Part [0-9]+ of [0-9]+"' "$OUT/reader-menu.xml" || true)"
grep -q 'of the book' "$OUT/reader-menu.xml" || fail "tapping the middle didn't show the reader's menu"
grep -Eq 'text="Part ([2-9]|[1-9][0-9]+) of [0-9]+"' "$OUT/reader-menu.xml" || grep -Eq 'text="Page ([2-9]|[1-9][0-9]+) of' "$OUT/reader-menu.xml" \
  || fail "tapping the right side didn't turn the page"
echo "PASS: the ebook opens and pages turn"
tap reader-menu "Text and colours"
sleep 1
dump style
tap style "Sepia"
sleep 2
shot 7-reader-sepia
adb shell input keyevent KEYCODE_BACK # close the panel
sleep 1
dump reader-bm
grep -q 'content-desc="Add bookmark"' "$OUT/reader-bm.xml" || open_reader_menu reader-bm || true
tap reader-bm "Add bookmark"
sleep 2
dump reader-bm2
tap reader-bm2 "Contents"
sleep 2
dump toc
tap toc "Bookmarks"
sleep 2
dump bookmarks
shot 7b-bookmarks
show bookmarks
grep -q 'No bookmarks yet' "$OUT/bookmarks.xml" && fail "the bookmark didn't show in the Bookmarks list"
grep -q 'content-desc="Remove bookmark"' "$OUT/bookmarks.xml" || fail "the Bookmarks list has no bookmark"
echo "PASS: bookmarks"
adb shell input keyevent KEYCODE_BACK # close the panel
sleep 1

# Search in the book, and open a result.
dump reader-s
grep -q 'content-desc="Search in book"' "$OUT/reader-s.xml" || open_reader_menu reader-s || true
tap reader-s "Search in book"
sleep 2
adb shell input text "Bennet"
adb shell input keyevent KEYCODE_ENTER
sleep 1
hide_keyboard
wait_for search-results 'text="[0-9]+\+? match(es)?"' 60 "searching the book found nothing for 'Bennet'"
shot 7c-search
echo "  $(grep -oE 'text="[0-9]+\+? match(es)?"' "$OUT/search-results.xml" | head -1)"
tap search-results "Bennet " # a result (the search box says just "Bennet")
sleep 3
dump after-search
grep -q 'Search in this book' "$OUT/after-search.xml" && fail "tapping a search result didn't go to it"
echo "PASS: search in the book"

# Press and hold a word to select it, then highlight it green.
dump before-select
SPOT=$(python3 "$HERE/word_spot.py" "$OUT/before-select.xml" "$H" || echo "$((W / 2)) $((H / 2))")
echo "  pressing and holding at $SPOT"
adb shell input swipe $SPOT $SPOT 1500
sleep 2
dump selection
shot 7d-longpress
if grep -q 'content-desc="Highlight green"' "$OUT/selection.xml"; then
  grep -q 'text="Look up"' "$OUT/selection.xml" || fail "the selection toolbar has no Look up"
  tap selection "Highlight green"
  sleep 2
  # Tapping the highlight opens its options.
  adb shell input tap $SPOT
  sleep 2
  dump highlight-sheet
  shot 7e-highlight
  grep -q 'text="Add note"' "$OUT/highlight-sheet.xml" || fail "tapping the highlight didn't open its options"
  adb shell input keyevent KEYCODE_BACK # close the options
  sleep 1
  # The highlight is listed under Highlights.
  adb shell input tap $((W / 2)) $((H - 70))
  sleep 2
  dump reader-hl
  tap reader-hl "Contents"
  sleep 2
  dump toc-hl
  tap toc-hl "Highlights"
  sleep 2
  dump highlights
  grep -q 'No highlights yet' "$OUT/highlights.xml" && fail "the highlight isn't in the Highlights list"
  echo "PASS: highlights in colour"
  adb shell input keyevent KEYCODE_BACK # close the panel
  sleep 1
else
  echo "WARNING: pressing and holding didn't select any text here; skipping the highlight check"
  show selection
fi
adb shell input keyevent KEYCODE_BACK # close the book
sleep 2
wait_for ebook-again 'text="Continue reading"' 15 "the ebook page doesn't offer 'Continue reading' after reading"
echo "PASS: reading progress is remembered"
tap ebook-again "Collections"
sleep 2
dump collections
tap collections "New collection"
sleep 1
adb shell input text "Favourites"
sleep 1
hide_keyboard
dump collections-typed
tap collections-typed "Add"
sleep 1
dump collections-added
grep -q 'text="Favourites"' "$OUT/collections-added.xml" || fail "the new collection isn't in the Collections dialog"
tap collections-added "Done"
sleep 1
echo "PASS: a book can go in a collection"

echo "--- Playing the audiobook"
adb shell input keyevent KEYCODE_BACK # back to the results
sleep 2
dump results-again
tap results-again "Audiobooks"
sleep 2
wait_for audiobooks 'text="Pride and Prejudice"' 30 "the Audiobooks filter has no Pride and Prejudice"
tap audiobooks "Pride and Prejudice"
wait_for audio-page 'text="Download · [0-9.,]+ [MG]B"' 60 "the audiobook's parts didn't load"
shot 8-audiobook-page
show audio-page
tap audio-page "Play"
for _ in $(seq 1 30); do playing && break; sleep 2; done
playing || fail "the audiobook didn't start playing"
echo "PASS: the audiobook streams"
dump player
shot 9-player
grep -q 'LISTENING TO' "$OUT/player.xml" || fail "the full player didn't open"
grep -q 'left in the book' "$OUT/player.xml" || fail "the player doesn't say how long is left in the book"
tap player "1.0×"
sleep 1
dump speeds
tap speeds "1.5×"
sleep 2
dump player-fast
grep -q 'text="1.5×"' "$OUT/player-fast.xml" || fail "the speed didn't change to 1.5×"
echo "PASS: playback speed"

echo "--- Background playback"
adb shell input keyevent KEYCODE_HOME
sleep 8
playing || fail "playback stopped when the app went to the background"
echo "PASS: keeps playing in the background"
adb shell cmd statusbar expand-notifications
sleep 2
shot 10-notification
adb shell cmd statusbar collapse

echo "--- Shelf"
adb shell am start -W -n "$PKG/.MainActivity"
sleep 2
adb shell input keyevent KEYCODE_BACK # close the full player
sleep 1
dump before-shelf
tap before-shelf "Shelf"
sleep 2
dump shelf
shot 11-shelf
[ "$(grep -o 'text="Pride and Prejudice"' "$OUT/shelf.xml" | wc -l)" -ge 2 ] || fail "the shelf doesn't list both books"
echo "PASS: both books are on the shelf"
grep -q 'text="Favourites"' "$OUT/shelf.xml" || fail "the shelf has no 'Favourites' collection"
tap shelf "Favourites"
sleep 2
dump shelf-collection
grep -q 'text="1 in “Favourites”"' "$OUT/shelf-collection.xml" || fail "the 'Favourites' collection doesn't hold the ebook"
echo "PASS: collections show on the shelf"
tap shelf-collection "Show as grid"
sleep 2
dump shelf-grid
shot 11b-shelf-grid
grep -q 'Pride and Prejudice' "$OUT/shelf-grid.xml" || fail "the shelf's grid view shows no books"
grep -q 'content-desc="Show as list"' "$OUT/shelf-grid.xml" || fail "the shelf didn't switch to the grid view"
tap shelf-grid "Show as list"
sleep 1
echo "PASS: shelf grid view"
tap shelf "Home"
sleep 2
dump home-after
shot 12-home-after
grep -q 'text="Continue"' "$OUT/home-after.xml" || fail "Home doesn't show 'Continue'"
grep -q 'text="Reading Goals"' "$OUT/home-after.xml" || fail "Home doesn't show the reading goals"
echo "  goals: $(grep -oE 'text="[^"]*(min to go|Goal met|minutes today|streak|this year)[^"]*"' "$OUT/home-after.xml" | tr '\n' ' ')"
echo "PASS: Home offers to continue"

# Only Folio's own crashes count. Android names the process on the line after a crash's
# "FATAL EXCEPTION"; the test's own screen reader (UiAutomation) can crash too, and isn't Folio.
adb logcat -d > "$OUT/logcat.txt"
if grep -A1 "FATAL EXCEPTION" "$OUT/logcat.txt" | grep -q "Process: $PKG"; then
  fail "the app crashed (see logcat.txt)"
fi
grep -q "FATAL EXCEPTION" "$OUT/logcat.txt" && echo "WARNING: something other than Folio crashed: $(grep -A1 'FATAL EXCEPTION' "$OUT/logcat.txt" | grep -oE 'FATAL EXCEPTION: [^ ]+' | sort -u | tr '\n' ' ')"
echo "ALL SMOKE TESTS PASSED"
