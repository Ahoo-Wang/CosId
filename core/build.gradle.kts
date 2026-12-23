/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

// Algorithms, SPI, assembly, registry and field filling (02-modules.md §1). Depends on slf4j-api only (02 §3).
plugins {
    id("cosid.library")
}

dependencies {
    implementation(libs.slf4j.api)
    // The in-memory store and fault injection of the TCK (02-modules.md §3: test scopes only).
    testImplementation(project(":store:tck"))
    // Captures the startup warning of friendly text in a zone that sets its clocks back.
    testImplementation(libs.logback.classic)
}
