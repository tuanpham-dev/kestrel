#!/usr/bin/env bash
# Checks the Google Play listing text in play/listing/en-US: title 30, short description 80 and full
# description 4000 characters at most (none empty), and none of the words or phrases below, which
# name something the Play build does not have (or a distribution it does not offer). Matching is
# case-insensitive and on whole words, so "search" does not trip "arch".
#   tools/check-play-listing.sh [DIR]     (exit 0 when the text fits, 1 when it does not, 2 when it cannot run)
set -uo pipefail
export LC_ALL=C.UTF-8
dir=${1:-$(cd "$(dirname "$0")/.." && pwd)/play/listing/en-US}
banned=("root mode" "accessibility" "camera" "Ubuntu" "Fedora" "Arch" "all files")
fail=0
for f in title:30 short_description:80 full_description:4000; do
    name=${f%%:*} max=${f##*:}
    file=$dir/$name.txt
    [ -r "$file" ] || { echo "check-play-listing: cannot read $file" >&2; exit 2; }
    text=$(<"$file")
    n=${#text}
    if [ "$n" -eq 0 ]; then echo "FAIL $name.txt is empty"; fail=1
    elif [ "$n" -gt "$max" ]; then echo "FAIL $name.txt has $n characters, the limit is $max"; fail=1
    else echo "ok   $name.txt: $n of $max characters"; fi
    for w in "${banned[@]}"; do
        if hit=$(grep -n -i -w -- "$w" "$file"); then
            echo "FAIL $name.txt mentions \"$w\": $(head -n1 <<<"$hit" | cut -c1-120)"; fail=1
        fi
    done
done
[ $fail = 0 ] && echo "listing ok" || echo "listing FAILED"
exit $fail
