/*
 * Copyright © 2024-2026 Lolaf.org
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
/**
 * Facts about a component that its code cannot show, read by the build to describe each component in machine-readable
 * metadata. Required settings are not declared here: a settings class is {@code @NullMarked}, and a field that is
 * neither {@code @Nullable} nor defaulted is required.
 *
 * <p>The constraints, such as {@link org.lolaf.staffix.api.metadata.Positive}, are the ones the settings need of Jakarta
 * Validation, under the same names, without depending on it. Unlike the other facts they are enforced: the engine checks
 * them on every component's settings before it creates any.
 */
package org.lolaf.staffix.api.metadata;
