/*
 * Copyright (c) 2017 Lukas Morawietz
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

package com.hewei.hukori.runtime.rhino;

import android.os.Build;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import com.android.dex.Dex;
import dalvik.system.InMemoryDexClassLoader;

import java.nio.ByteBuffer;

/**
 * @author F43nd1r
 * @since 24.10.2017
 */

@RequiresApi(api = Build.VERSION_CODES.O)
public class InMemoryAndroidClassLoader extends BaseAndroidClassLoader {
    @Nullable
    private Dex last;
    private ClassLoader latest;

    public InMemoryAndroidClassLoader(ClassLoader parent) {
        super(parent);
        latest = parent;
    }

    @Override
    protected Class<?> loadClass(@NonNull Dex dex, @NonNull String name) throws ClassNotFoundException {
        // New definitions delegate to previous ones, retaining class identity without
        // merging the entire accumulated DEX on every generated member.
        latest = new InMemoryDexClassLoader(ByteBuffer.wrap(dex.getBytes()), latest);
        return latest.loadClass(name);
    }

    @Override public Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        return latest.loadClass(name);
    }

    @Nullable
    @Override
    protected Dex getLastDex() {
        return last;
    }

    @Override
    protected void reset() {
        last = null;
        latest = getParent();
    }
}
