/*
 * gremlin
 *
 * Copyright (c) 2025 Jason Penilla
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
package xyz.jpenilla.gremlin.runtime;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalUnit;
import java.util.List;
import java.util.stream.Stream;
import org.jspecify.annotations.NullMarked;

@NullMarked
public final class DependencyCache {
    private final Path dir;

    public DependencyCache(final Path cacheDirectory) {
        this.dir = cacheDirectory;
    }

    public Path cacheDirectory() {
        return this.dir;
    }

    /**
     * Delete cached entries that haven't been used/resolved for over an hour.
     */
    public void cleanup() {
        this.cleanup(1, ChronoUnit.HOURS);
    }

    /**
     * Delete cached entries that haven't been used/resolved for the provided
     * time period. Periods shorter than 5 minutes are treated as 5 minutes,
     * since last-used times are only recorded at that resolution.
     *
     * @param deleteUnusedFor unused time
     * @param unit            unused time unit
     */
    public void cleanup(final long deleteUnusedFor, final TemporalUnit unit) {
        if (!Files.isDirectory(this.dir)) {
            return;
        }
        // Last-used times are only rewritten when this stale, so a shorter period could delete jars in use
        final long unusedMillis = Math.max(
            Duration.of(deleteUnusedFor, unit).toMillis(),
            DependencyResolver.LAST_USED_RESOLUTION.toMillis()
        );
        try (final Stream<Path> s = Files.walk(this.dir)) {
            for (final Path f : s.toList()) {
                if (Files.isRegularFile(f) && f.getFileName().toString().endsWith(DependencyResolver.TMP_SUFFIX)) {
                    // Left behind by a process that died mid-download or mid-processing
                    final long modified;
                    try {
                        modified = Files.getLastModifiedTime(f).toMillis();
                    } catch (final NoSuchFileException e) {
                        continue; // moved into place since the walk listed it
                    }
                    final long sinceModified = System.currentTimeMillis() - modified;
                    if (sinceModified > unusedMillis) {
                        Files.deleteIfExists(f);
                        this.deleteEmptyParents(f);
                    }
                } else if (Files.isRegularFile(f) && f.getFileName().toString().endsWith(".jar")) {
                    final long lastUsed = DependencyResolver.lastUsed(f);
                    if (lastUsed == -1) {
                        continue;
                    }
                    final long sinceUsed = System.currentTimeMillis() - lastUsed;
                    if (sinceUsed > unusedMillis) {
                        Files.delete(f);
                        Files.deleteIfExists(DependencyResolver.lastUsedFile(f));
                        Files.deleteIfExists(DependencyResolver.lockFile(f));
                        Files.deleteIfExists(DependencyResolver.hashesFile(f));
                        this.deleteEmptyParents(f);
                    }
                }
            }
        } catch (final IOException e) {
            throw new UncheckedIOException("Failed to clean cache", e);
        }
    }

    private void deleteEmptyParents(final Path path) throws IOException {
        final Path parent = path.getParent();
        if (parent.toAbsolutePath().equals(this.dir.toAbsolutePath())) {
            return;
        }
        final List<Path> siblings;
        try (final Stream<Path> st = Files.list(parent)) {
            siblings = st.toList();
        }
        if (siblings.isEmpty()) {
            Files.delete(parent);
            this.deleteEmptyParents(parent);
        }
    }
}
