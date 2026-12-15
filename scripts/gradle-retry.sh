#!/usr/bin/env bash
#
# Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#      http://www.apache.org/licenses/LICENSE-2.0
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#
# Runs ./gradlew with the given arguments, and once more when the first run failed only because a dependency could not
# be resolved (a transient miss of a remote repository). Any other failure, such as a failing test, is returned as is.
set -uo pipefail

LOG="$(mktemp)"
trap 'rm -f "$LOG"' EXIT

./gradlew "$@" 2>&1 | tee "$LOG"
status=${PIPESTATUS[0]}
# A build reports each failure in a "* What went wrong:" block, and several when tasks run in parallel: retry only when
# every one of them is a dependency resolution failure.
failures=$(grep -c "^\* What went wrong:" "$LOG")
resolution_failures=$(grep -cE "^> Could not resolve all (files|dependencies|artifacts) for configuration" "$LOG")
if [ "$status" -ne 0 ] && [ "$failures" -gt 0 ] && [ "$failures" -eq "$resolution_failures" ]; then
  echo "::warning::Dependency resolution failed, retrying once: $(grep -m1 'Could not find\|Could not resolve' "$LOG")"
  sleep 15
  ./gradlew "$@" --refresh-dependencies
  status=$?
fi
exit "$status"
