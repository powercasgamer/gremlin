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

import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Download settings for {@link DependencyResolver}, read from system properties.
 *
 * <ul>
 *     <li>{@code gremlin.connectTimeout}: time to establish a connection. Default {@code 10s}.</li>
 *     <li>{@code gremlin.requestTimeout}: time until response headers arrive. Default {@code 30s}.</li>
 *     <li>{@code gremlin.downloadTimeout}: time limit for one download from one repository,
 *     body included. Default {@code 5m}.</li>
 *     <li>{@code gremlin.maxDownloadSize}: largest file to download, in bytes, or with a
 *     {@code k}, {@code m} or {@code g} suffix. Default {@code 256m}.</li>
 *     <li>{@code gremlin.retries}: extra attempts per repository after a connection failure,
 *     a timeout waiting for headers, or a 5xx or 429 response. Default {@code 2}.</li>
 *     <li>{@code gremlin.repositories}: comma-separated repository URLs that replace the
 *     repositories of every dependency set, for example an internal mirror.</li>
 * </ul>
 *
 * <p>Durations are a number of seconds ({@code 30}), a number with an {@code ms}, {@code s},
 * {@code m} or {@code h} suffix ({@code 30s}), or ISO-8601 ({@code PT30S}).</p>
 */
@NullMarked
record ResolverSettings(
    Duration connectTimeout,
    Duration requestTimeout,
    Duration downloadTimeout,
    long maxDownloadSize,
    int retries,
    @Nullable List<String> repositories
) {
    static final String PREFIX = "gremlin.";

    static ResolverSettings fromSystemProperties() {
        return new ResolverSettings(
            duration("connectTimeout", Duration.ofSeconds(10)),
            duration("requestTimeout", Duration.ofSeconds(30)),
            duration("downloadTimeout", Duration.ofMinutes(5)),
            size("maxDownloadSize", 256L * 1024 * 1024),
            parseRetries(),
            parseRepositories()
        );
    }

    private static @Nullable String property(final String name) {
        final @Nullable String value = System.getProperty(PREFIX + name);
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static IllegalArgumentException invalid(final String name, final String value, final String expected) {
        return new IllegalArgumentException("Invalid value for system property " + PREFIX + name + ": '" + value + "' (expected " + expected + ")");
    }

    static Duration duration(final String name, final Duration def) {
        final @Nullable String value = property(name);
        if (value == null) {
            return def;
        }
        final Duration parsed;
        try {
            parsed = parseDuration(value);
        } catch (final NumberFormatException | DateTimeParseException e) {
            throw invalid(name, value, "a duration such as 30, 30s, 5m or PT30S");
        }
        if (parsed.isNegative() || parsed.isZero()) {
            throw invalid(name, value, "a positive duration");
        }
        return parsed;
    }

    private static Duration parseDuration(final String value) {
        final String v = value.toLowerCase(Locale.ROOT);
        if (v.startsWith("p")) {
            return Duration.parse(value);
        }
        if (v.endsWith("ms")) {
            return Duration.ofMillis(Long.parseLong(v.substring(0, v.length() - 2)));
        }
        if (v.endsWith("s")) {
            return Duration.ofSeconds(Long.parseLong(v.substring(0, v.length() - 1)));
        }
        if (v.endsWith("m")) {
            return Duration.ofMinutes(Long.parseLong(v.substring(0, v.length() - 1)));
        }
        if (v.endsWith("h")) {
            return Duration.ofHours(Long.parseLong(v.substring(0, v.length() - 1)));
        }
        return Duration.ofSeconds(Long.parseLong(v));
    }

    static long size(final String name, final long def) {
        final @Nullable String value = property(name);
        if (value == null) {
            return def;
        }
        final String v = value.toLowerCase(Locale.ROOT);
        final long multiplier = switch (v.charAt(v.length() - 1)) {
            case 'k' -> 1024L;
            case 'm' -> 1024L * 1024;
            case 'g' -> 1024L * 1024 * 1024;
            default -> 1L;
        };
        final long parsed;
        try {
            parsed = Math.multiplyExact(Long.parseLong(multiplier == 1 ? v : v.substring(0, v.length() - 1)), multiplier);
        } catch (final NumberFormatException | ArithmeticException e) {
            throw invalid(name, value, "a size such as 268435456, 512k or 256m");
        }
        if (parsed <= 0) {
            throw invalid(name, value, "a positive size");
        }
        return parsed;
    }

    private static int parseRetries() {
        final @Nullable String value = property("retries");
        if (value == null) {
            return 2;
        }
        final int parsed;
        try {
            parsed = Integer.parseInt(value);
        } catch (final NumberFormatException e) {
            throw invalid("retries", value, "a whole number");
        }
        if (parsed < 0 || parsed > 10) {
            throw invalid("retries", value, "0 to 10");
        }
        return parsed;
    }

    private static @Nullable List<String> parseRepositories() {
        final @Nullable String value = property("repositories");
        if (value == null) {
            return null;
        }
        final List<String> repos = Arrays.stream(value.split(","))
            .map(String::trim)
            .filter(s -> !s.isEmpty())
            .toList();
        if (repos.isEmpty()) {
            throw invalid("repositories", value, "comma-separated repository URLs");
        }
        return repos;
    }
}
