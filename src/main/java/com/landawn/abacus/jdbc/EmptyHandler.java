/*
 * Copyright (c) 2021, Haiyang Li.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.landawn.abacus.jdbc;

import com.landawn.abacus.annotation.Internal;
import com.landawn.abacus.jdbc.dao.DaoBase;

/**
 * Default no-op handler for every DAO proxy, including read-only and non-update variants.
 * A {@link com.landawn.abacus.jdbc.annotation.Handler} with neither a qualifier nor a handler
 * implementation resolves to a shared instance. Both hooks inherit their empty implementations
 * from {@link Jdbc.Handler}.
 *
 * @see com.landawn.abacus.jdbc.annotation.Handler#impl()
 */
@Internal
public final class EmptyHandler implements Jdbc.Handler<DaoBase<?, ?>> {
    /** Creates a stateless handler for the framework's handler factory. */
    public EmptyHandler() {
        // Required for reflective construction.
    }
}
