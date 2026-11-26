#!/usr/bin/env bash
# Compute check: llama.cpp's Vulkan backend on Turnip against its CPU run. Ten fixed factual
# prompts, greedy decoding (llama-simple), all layers on the GPU (-ngl 99) versus none (-ngl 0):
# the answers must match. llama-bench records prompt and generation tokens per second for both.
# Runs in the guest of a connected device through tools/guest-run.sh; expects ~/llama.cpp built
# with -DGGML_VULKAN=ON and the model in ~/models.
#   tests/accept/compute.sh [MODEL.gguf]
set -euo pipefail
cd "$(dirname "$0")/../.."
MODEL=${1:-Llama-3.2-3B-Instruct-Q4_K_M.gguf}
[[ $MODEL =~ ^[A-Za-z0-9._-]+$ ]] || { echo "bad model name: $MODEL" >&2; exit 2; }
OUT=$(mktemp)
trap 'rm -f "$OUT"' EXIT
# The answer is the start of the continuation (40 characters): GPU rounding may change words
# after it, which is reported but does not fail the check. A run that fails or prints nothing
# fails the check.
KESTREL_USER=kestrel tools/guest-run.sh '
cd ~/llama.cpp/build/bin || { echo "compute FAIL: no ~/llama.cpp/build/bin"; exit 1; }
M=~/models/'"$MODEL"'
[ -f "$M" ] || { echo "compute FAIL: no model $M"; exit 1; }
cat > /tmp/.prompts <<EOP
The capital of France is
The chemical symbol for gold is
The largest planet in the Solar System is
Water boils at sea level at a temperature of
The author of Romeo and Juliet is
The speed of light in vacuum is about
The longest river in Africa is
The year the Second World War ended was
The smallest prime number is
The square root of 144 is
EOP
bad=0; n=0
while IFS= read -r p; do
    n=$((n + 1))
    if ! cpu=$(./llama-simple -m "$M" -n 12 -ngl 0 "$p" 2>/tmp/.cpu.err </dev/null | tr "\n" " "); then cpu=; fi
    if ! gpu=$(./llama-simple -m "$M" -n 12 -ngl 99 "$p" 2>/tmp/.gpu.err </dev/null | tr "\n" " "); then gpu=; fi
    a=$(printf "%s" "${cpu#"$p"}" | cut -c1-40); b=$(printf "%s" "${gpu#"$p"}" | cut -c1-40)
    if [ -z "$cpu" ] || [ -z "$gpu" ]; then r="FAILED RUN"; bad=$((bad + 1)); tail -2 /tmp/.cpu.err /tmp/.gpu.err
    elif [ "$cpu" = "$gpu" ]; then r=identical
    elif [ "$a" = "$b" ]; then r="same answer"
    else r=DIFFERENT; bad=$((bad + 1)); fi
    echo "$r | $p | cpu: $cpu | gpu: $gpu"
done < /tmp/.prompts
rm -f /tmp/.prompts /tmp/.cpu.err /tmp/.gpu.err
echo "--- tokens per second"
./llama-bench -m "$M" -ngl 99 -p 128 -n 64 -r 2 2>/dev/null </dev/null | grep -E "model|---|llama" || true
./llama-bench -m "$M" -ngl 0 -p 128 -n 64 -r 2 2>/dev/null </dev/null | grep -E "llama" || true
if [ "$n" -eq 10 ] && [ "$bad" -eq 0 ]; then echo "compute PASS: 10 of 10 answers match"; else echo "compute FAIL: $bad of $n prompts differ or failed"; fi
' | tee "$OUT"
grep -q '^compute PASS' "$OUT"
