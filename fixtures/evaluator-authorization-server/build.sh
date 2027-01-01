#!/usr/bin/env bash
set -euo pipefail

fixture_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
cd -- "${1:?Supply the path to the companion Wanaku source checkout}"

# Reuse the selected revision's server entry point and Cargo dependencies. The
# extra binary has one change to application assembly and shares the stock build.
main=server/src/main.rs
assembly='let app = App::build(&settings, resources)'
if [[ $(grep -Fc "$assembly" "$main") != 1 ]]; then
    printf '%s\n' 'Cannot locate the Wanaku application assembly call' >&2
    exit 1
fi

bin_dir=server/src/bin
mkdir -p -- "$bin_dir"
entry_point="$bin_dir/wanaku-evaluator-authorization-server.rs"
(set -o noclobber; > "$entry_point")
trap 'rm -f -- "$entry_point"' EXIT

# The copy is one directory below main.rs, so its private module needs an explicit path.
sed -e 's|^mod import;$|#[path = "../import.rs"]\nmod import;|' \
    -e 's/App::build(\&settings, resources)/App::build_with_filters(\&settings, resources, test_namespace_grants::register)/' "$main" > "$entry_point"
cat "$fixture_dir/adapter.rs" >> "$entry_point"

cargo build --locked --bin wanaku-evaluator-authorization-server
