/*
 * Copyright (c) 2026, Haiyang Li.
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

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

/**
 * Shared test helper for invoking the system {@link JavaCompiler} via {@link JavaCompiler#getTask}
 * rather than {@link javax.tools.Tool#run}.
 *
 * <p>WHY: {@code ToolProvider.getSystemJavaCompiler().run(...)} goes through {@code com.sun.tools.javac.main.Main.compile(String[])},
 * which unconditionally writes {@code javac.<timestamp>.args} crash-dump files into the project working directory on JDK 21
 * whenever {@code javac} or an annotation processor aborts abnormally. Using {@code getTask(...)} bypasses {@code Main.compile}
 * completely so no {@code javac.*.args} files are ever generated in the workspace while preserving identical diagnostic output.</p>
 */
final class TestJavaCompiler {

    private static final Set<String> TWO_ARG_OPTIONS = Set.of("-encoding", "-classpath", "-cp", "--class-path", "-processor", "-processorpath",
            "--processor-path", "-d", "-s", "-h", "-source", "-target", "--release", "-sourcepath", "--source-path", "-p", "--module-path", "-bootclasspath",
            "-extdirs", "-endorseddirs", "-implicit");

    private TestJavaCompiler() {
    }

    /**
     * Compiles Java sources with the given {@code javac}-style CLI arguments, writing diagnostics to {@code diagnostics}
     * and returning {@code 0} on success or {@code 1} on failure.
     *
     * @param diagnostics destination stream for compiler output and diagnostics (UTF-8); must not be {@code null}
     * @param args {@code javac} options followed by source file paths
     * @return {@code 0} if compilation succeeded, {@code 1} otherwise
     */
    static int run(final OutputStream diagnostics, final String... args) {
        Objects.requireNonNull(diagnostics, "diagnostics");
        final JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("No system JavaCompiler available (run tests on a JDK, not a JRE)");
        }

        final List<String> options = new ArrayList<>();
        final List<String> sourceFiles = new ArrayList<>();
        Charset encoding = StandardCharsets.UTF_8;

        for (int i = 0; i < args.length; i++) {
            final String arg = args[i];
            if (arg.startsWith("-")) {
                options.add(arg);
                if (TWO_ARG_OPTIONS.contains(arg) && i + 1 < args.length) {
                    final String value = args[++i];
                    options.add(value);
                    if ("-encoding".equals(arg)) {
                        encoding = Charset.forName(value);
                    }
                }
            } else {
                sourceFiles.add(arg);
            }
        }

        final StringWriter out = new StringWriter();
        boolean compiled = false;

        try (StandardJavaFileManager fileManager = compiler.getStandardFileManager(null, null, encoding)) {
            final Iterable<? extends JavaFileObject> units = fileManager.getJavaFileObjectsFromStrings(sourceFiles);
            try {
                compiled = Boolean.TRUE.equals(compiler.getTask(out, fileManager, null, options, null, units).call());
            } catch (final RuntimeException e) {
                e.printStackTrace(new PrintWriter(out));
                compiled = false;
            }
        } catch (final IOException e) {
            throw new UncheckedIOException("Failed to close JavaFileManager after test compilation", e);
        }

        try {
            final String text = out.toString();
            if (!text.isEmpty()) {
                diagnostics.write(text.getBytes(StandardCharsets.UTF_8));
            }
        } catch (final IOException e) {
            throw new UncheckedIOException("Failed to write compiler diagnostics", e);
        }

        return compiled ? 0 : 1;
    }
}
