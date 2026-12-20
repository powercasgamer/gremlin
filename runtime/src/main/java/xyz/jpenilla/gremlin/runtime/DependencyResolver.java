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
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import xyz.jpenilla.gremlin.runtime.logging.GremlinLogger;
import xyz.jpenilla.gremlin.runtime.util.HashResult;
import xyz.jpenilla.gremlin.runtime.util.HashingAlgorithm;
import xyz.jpenilla.gremlin.runtime.util.MultiAlgorithmHasher;
import xyz.jpenilla.gremlin.runtime.util.Util;

@NullMarked
public final class DependencyResolver implements AutoCloseable {
    private static final MultiAlgorithmHasher MULTI_HASHER = new MultiAlgorithmHasher(HashingAlgorithm.SHA1, HashingAlgorithm.SHA256);
    @SuppressWarnings("RegExpUnnecessaryNonCapturingGroup")
    private static final Pattern UNIQUE_SNAPSHOT = Pattern.compile("(?:.+)-(\\d{8}\\.\\d{6}-\\d+)");
    private static final String USER_AGENT_HEADER = "User-Agent";
    private static final String USER_AGENT = "gremlin";
    static final String TMP_SUFFIX = ".tmp";
    private static final Duration LOCK_TIMEOUT = Duration.ofMinutes(10);
    private static final Duration PROGRESS_INTERVAL = Duration.ofSeconds(10);
    private static final Duration RETRY_BACKOFF = Duration.ofMillis(500);
    /**
     * How stale a jar's last-used time may get before it is rewritten. {@link DependencyCache#cleanup}
     * never uses a shorter unused period than this.
     */
    static final Duration LAST_USED_RESOLUTION = Duration.ofMinutes(5);
    private static final Map<Path, Object> FILE_LOCKS = new ConcurrentHashMap<>();

    private final GremlinLogger logger;
    private final ResolverSettings settings;
    private final HttpClient client;
    private final Map<String, ClassLoaderIsolatedJarProcessorProvider> isolatedProcessorProviders = new ConcurrentHashMap<>();
    private final Map<Thread, Object> resolving = new HashMap<>();
    private volatile boolean closed = false;

    public DependencyResolver(final GremlinLogger logger) {
        this.logger = logger;
        this.settings = ResolverSettings.fromSystemProperties();
        this.client = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(this.settings.connectTimeout())
            .build();
    }

    /**
     * Closes any isolated {@link ClassLoader ClassLoaders} that were opened in the process of resolving
     * dependencies.
     */
    @Override
    public synchronized void close() {
        if (this.closed) {
            throw new IllegalStateException("Already closed");
        }
        if (!this.resolving.isEmpty()) {
            throw new IllegalStateException("Cannot close while resolving");
        }
        this.closed = true;
        @Nullable Exception e = null;
        for (final ClassLoaderIsolatedJarProcessorProvider provider : this.isolatedProcessorProviders.values()) {
            try {
                provider.loader().close();
            } catch (final Exception ex) {
                if (e == null) {
                    e = ex;
                } else {
                    e.addSuppressed(ex);
                }
            }
        }
        this.isolatedProcessorProviders.clear();
        if (e != null) {
            throw Util.rethrow(e);
        }

        // JDK 21+
        //noinspection ConstantValue,RedundantClassCall
        if (AutoCloseable.class.isInstance(this.client)) {
            try {
                ((AutoCloseable) this.client).close();
            } catch (final Exception ex) {
                throw new RuntimeException("Failed to close HttpClient", ex);
            }
        }
    }

    public ResolvedDependencySet resolve(final DependencySet dependencySet, final DependencyCache cache) {
        return this.resolve(dependencySet, cache, cache);
    }

    public ResolvedDependencySet resolve(
        final DependencySet dependencySet,
        final DependencyCache cache,
        final DependencyCache extensionDependencyCache
    ) {
        synchronized (this) {
            if (this.closed) {
                throw new IllegalStateException("This " + DependencyResolver.class.getSimpleName() + " has been closed");
            }
            this.resolving.put(Thread.currentThread(), new Object());
        }
        try {
            return this.resolve_(dependencySet, cache, extensionDependencyCache);
        } finally {
            synchronized (this) {
                this.resolving.remove(Thread.currentThread());
            }
        }
    }

    private ResolvedDependencySet resolve_(
        final DependencySet dependencySet,
        final DependencyCache cache,
        final DependencyCache extensionDependencyCache
    ) {
        final Map<Dependency, Path> resolved = new ConcurrentHashMap<>();
        final AtomicBoolean didWork = new AtomicBoolean(false);
        final DownloadStats stats = new DownloadStats();
        final List<String> repositories = this.repositories(dependencySet);

        final Runnable doingWork = () -> {
            if (didWork.compareAndSet(false, true)) {
                this.logger.info("Resolving dependencies...");
            }
        };

        final ExecutorService executor = this.makeExecutor();

        final Map<String, JarProcessor> processors = this.createJarProcessors(dependencySet, repositories, executor, extensionDependencyCache, doingWork, stats);

        final List<Callable<Void>> tasks = dependencySet.dependencies().stream().map(dep -> (Callable<Void>) () -> {
            try {
                final FileWithHashes resolve = this.resolve(dep, repositories, cache, doingWork, stats);
                if (!resolve.path().getFileName().toString().endsWith(".jar")) {
                    resolved.put(dep, resolve.path());
                    return null;
                }

                final Path processed = processJar(resolve, processors, doingWork);

                resolved.put(dep, processed);
            } catch (final IOException | IllegalArgumentException e) {
                throw new RuntimeException("Exception resolving " + dep, e);
            }
            return null;
        }).toList();

        executeTasks(executor, tasks);

        Util.shutdownExecutor(executor, TimeUnit.MILLISECONDS, 50L);

        if (didWork.get()) {
            final int files = stats.files.get();
            if (files == 0) {
                this.logger.info("Done resolving dependencies.");
            } else {
                this.logger.info("Done resolving dependencies. Downloaded %d file%s (%s) in %.1fs.".formatted(
                    files, files == 1 ? "" : "s", formatBytes(stats.bytes.get()),
                    (System.nanoTime() - stats.startNanos) / 1e9));
            }
        }

        return new ResolvedDependencySet(Map.copyOf(resolved));
    }

    private static Path processJar(
        final FileWithHashes resolved,
        final Map<String, JarProcessor> processors,
        final Runnable doingWork
    ) throws IOException {
        final Path jarPath = resolved.path();

        Path in = jarPath;

        for (final Map.Entry<String, JarProcessor> processorEntry : processors.entrySet()) {
            final String extName = processorEntry.getKey();
            final JarProcessor processor = processorEntry.getValue();

            final String postfix = extName + '-' + cacheKey(processor, in, resolved);
            final String outputName = jarPath.getFileName().toString().replace(".jar", '-' + postfix + ".jar");
            final Path out = jarPath.resolveSibling(outputName);

            if (Files.isRegularFile(out)) {
                writeLastUsed(out);
                in = out;
                continue;
            }

            doingWork.run();
            final Path outTmp = out.resolveSibling(out.getFileName() + "." + UUID.randomUUID() + TMP_SUFFIX);
            try {
                processor.process(in, outTmp);
                moveIntoPlace(outTmp, out);
            } finally {
                Files.deleteIfExists(outTmp);
            }
            writeLastUsed(out);
            in = out;
        }

        return in;
    }

    private static String cacheKey(final JarProcessor processor, final Path input, final FileWithHashes resolved) throws IOException {
        final String inputHash = input.toAbsolutePath().equals(resolved.path().toAbsolutePath())
            ? resolved.sha1().asHexString()
            : HashingAlgorithm.SHA1.hashFile(input).asHexString();
        final @Nullable String processorKey = processor.cacheKey();
        if (processorKey == null) {
            return inputHash;
        }
        final String processorKeyHash = HashingAlgorithm.SHA1.hashString(processorKey).asHexString();
        return HashingAlgorithm.SHA1.hashString(processorKeyHash + inputHash).asHexString();
    }

    private List<String> repositories(final DependencySet dependencySet) {
        final @Nullable List<String> override = this.settings.repositories();
        return override != null ? override : dependencySet.repositories();
    }

    private Map<String, JarProcessor> createJarProcessors(
        final DependencySet dependencySet,
        final List<String> repositories,
        final ExecutorService executor,
        final DependencyCache extensionDependencyCache,
        final Runnable attemptingDownloadCallback,
        final DownloadStats stats
    ) {
        final Map<String, JarProcessor> processors = new LinkedHashMap<>();
        for (final Map.Entry<String, Extension<?>> entry : dependencySet.extensions().entrySet()) {
            final String extName = entry.getKey();
            @SuppressWarnings("unchecked") final Extension<Object> ext = (Extension<Object>) entry.getValue();
            final @Nullable Object state = dependencySet.extensionData(extName);
            if (state == null) {
                continue;
            }

            final List<Dependency> deps = Util.sorted(ext.dependencies(state));

            if (deps.isEmpty()) {
                try {
                    final Constructor<?> ctr = Class.forName(
                        ext.processorName(),
                        true,
                        ext.getClass().getClassLoader()
                    ).getDeclaredConstructors()[0];
                    processors.put(extName, (JarProcessor) ctr.newInstance(state));
                } catch (final Exception ex) {
                    throw Util.rethrow(ex);
                }
                continue;
            }

            final ClassLoaderIsolatedJarProcessorProvider provider = this.isolatedProcessorProviders.computeIfAbsent(isolatedProcessorProviderKey(ext, deps), $ -> {
                final List<URL> depPaths = new CopyOnWriteArrayList<>();
                final List<Callable<Void>> tasks = deps.stream().map(dep -> (Callable<Void>) () -> {
                    try {
                        depPaths.add(this.resolve(dep, repositories, extensionDependencyCache, attemptingDownloadCallback, stats).path().toUri().toURL());
                        return null;
                    } catch (final IOException ex) {
                        throw Util.rethrow(ex);
                    }
                }).toList();
                executeTasks(executor, tasks);
                depPaths.add(Util.classpathUrl(ext.getClass()));

                final var loader = new URLClassLoader(depPaths.toArray(URL[]::new), ext.getClass().getClassLoader()) {
                    Class<?> load(final String name) throws ClassNotFoundException {
                        return this.findClass(name);
                    }
                };

                try {
                    final Constructor<?> ctr = loader.load(ext.processorName()).getDeclaredConstructors()[0];
                    return new ClassLoaderIsolatedJarProcessorProvider(loader, ctr);
                } catch (final Exception e) {
                    throw Util.rethrow(e);
                }
            });

            processors.put(extName, provider.processor(state));
        }
        return Collections.unmodifiableMap(processors);
    }

    private static String isolatedProcessorProviderKey(final Extension<Object> ext, final List<Dependency> deps) {
        return ext.getClass().getName() + ':' + ext.processorName() + ':' + deps.hashCode();
    }

    private static void executeTasks(final ExecutorService executor, final List<Callable<Void>> tasks) {
        try {
            // Each download is bounded by its own timeouts, so no overall limit here
            final List<Future<Void>> result = executor.invokeAll(tasks);
            @Nullable RuntimeException err = null;
            for (final Future<Void> f : result) {
                try {
                    f.get();
                } catch (final ExecutionException | CancellationException e) {
                    if (err == null) {
                        err = new RuntimeException("Exception(s) resolving dependencies");
                    }
                    if (e instanceof ExecutionException) {
                        err.addSuppressed(e.getCause());
                    } else {
                        err.addSuppressed(e);
                    }
                }
            }
            if (err != null) {
                throw err;
            }
        } catch (final InterruptedException e) {
            throw Util.rethrow(e);
        }
    }

    @SuppressWarnings("try")
    private FileWithHashes resolve(
        final Dependency dependency,
        final List<String> repositories,
        final DependencyCache cache,
        final Runnable attemptingDownloadCallback,
        final DownloadStats stats
    ) throws IOException {
        final String mavenArtifactPath = String.format(
            "%s/%s/%s/%s-%s%s.%s",
            dependency.group().replace('.', '/'),
            dependency.name(),
            nonUniqueSnapshotIfSnapshot(dependency.version()),
            dependency.name(),
            dependency.version(),
            dependency.classifier() == null ? "" : '-' + dependency.classifier(),
            dependency.extension()
        );
        final Path outputFile = cache.cacheDirectory().resolve(mavenArtifactPath);
        Util.mkParentDirs(outputFile);
        // In-process lock first: a JVM may hold only one FileLock per file, so threads
        // must not contend on the FileChannel lock itself.
        synchronized (lockFor(outputFile)) {
            // Closing the channel releases the lock
            try (FileChannel ignored = acquireFileLock(lockFile(outputFile))) {
                return this.resolveLocked(dependency, repositories, mavenArtifactPath, outputFile, attemptingDownloadCallback, stats);
            }
        }
    }

    private FileWithHashes resolveLocked(
        final Dependency dependency,
        final List<String> repositories,
        final String mavenArtifactPath,
        final Path outputFile,
        final Runnable attemptingDownloadCallback,
        final DownloadStats stats
    ) throws IOException {
        if (Files.exists(outputFile)) {
            final FileWithHashes result = cachedHashes(outputFile);
            if (dependency.sha256().equalsIgnoreCase(result.sha256().asHexString())) {
                writeLastUsed(outputFile);
                return result;
            }
            Files.delete(outputFile);
            Files.deleteIfExists(hashesFile(outputFile));
        }
        attemptingDownloadCallback.run();
        final List<String> failures = new ArrayList<>();
        for (String repository : repositories) {
            if (!repository.endsWith("/")) {
                repository = repository + '/';
            }
            final String urlString = repository + mavenArtifactPath;

            final HttpRequest request;
            try {
                request = HttpRequest.newBuilder(new URI(urlString))
                    .GET()
                    .timeout(this.settings.requestTimeout())
                    .header(USER_AGENT_HEADER, USER_AGENT)
                    .build();
            } catch (final URISyntaxException e) {
                throw Util.rethrow(e);
            }
            for (int attempt = 0; ; attempt++) {
                // Unique per attempt, so concurrent writers never share a temp file
                final Path tmp = outputFile.resolveSibling(outputFile.getFileName() + "." + UUID.randomUUID() + TMP_SUFFIX);
                try {
                    this.logger.debug("Attempting download " + urlString);
                    final long start = System.nanoTime();
                    final @Nullable Failure failure = this.download(request, tmp, outputFile.getFileName().toString());
                    if (failure != null) {
                        if (failure.retryable() && attempt < this.settings.retries()) {
                            final Duration backoff = RETRY_BACKOFF.multipliedBy(1L << attempt);
                            this.logger.debug("Failed to download %s: %s. Retrying in %dms.".formatted(urlString, failure.message(), backoff.toMillis()));
                            sleep(backoff);
                            continue;
                        }
                        this.logger.debug("Failed to download " + urlString + ": " + failure.message());
                        failures.add(urlString + ": " + failure.message());
                        break;
                    }
                    final FileWithHashes downloaded = withHashes(tmp);
                    if (!dependency.sha256().equalsIgnoreCase(downloaded.sha256().asHexString())) {
                        final String msg = "hash mismatch (expected: %s, got: %s)".formatted(dependency.sha256(), downloaded.sha256().asHexString());
                        this.logger.warn("Discarding download " + urlString + ": " + msg);
                        failures.add(urlString + ": " + msg);
                        break;
                    }
                    final long size = Files.size(tmp);
                    moveIntoPlace(tmp, outputFile);
                    writeHashes(outputFile, downloaded);
                    stats.files.incrementAndGet();
                    stats.bytes.addAndGet(size);
                    this.logger.debug("Downloaded %s (%s) in %dms".formatted(urlString, formatBytes(size), (System.nanoTime() - start) / 1_000_000));
                    writeLastUsed(outputFile);
                    return new FileWithHashes(outputFile, downloaded.sha256(), downloaded.sha1());
                } finally {
                    Files.deleteIfExists(tmp);
                }
            }
        }
        throw new IllegalStateException("Could not resolve %s from any of %s:%n  %s".formatted(
            dependency, repositories, String.join("\n  ", failures)));
    }

    /**
     * A failed download attempt.
     *
     * @param message   why it failed
     * @param retryable whether trying the same URL again may help
     */
    private record Failure(String message, boolean retryable) {}

    /**
     * Downloads to {@code target}, bounded by the download timeout (body included) and the
     * maximum download size. Logs progress while a download runs longer than
     * {@link #PROGRESS_INTERVAL}.
     *
     * @return {@code null} on success, otherwise why the download failed
     */
    private @Nullable Failure download(final HttpRequest request, final Path target, final String displayName) throws IOException {
        final long maxSize = this.settings.maxDownloadSize();
        final AtomicLong received = new AtomicLong();
        final AtomicLong expected = new AtomicLong(-1);
        final CompletableFuture<HttpResponse<@Nullable Path>> future = this.client.sendAsync(request, info -> {
            if (info.statusCode() != 200) {
                return HttpResponse.BodySubscribers.replacing(null);
            }
            final long contentLength = info.headers().firstValueAsLong("Content-Length").orElse(-1L);
            if (contentLength > maxSize) {
                return HttpResponse.BodySubscribers.replacing(null);
            }
            expected.set(contentLength);
            return new LimitingSubscriber(HttpResponse.BodySubscribers.ofFile(target), maxSize, received);
        });
        final Duration timeout = this.settings.downloadTimeout();
        final long deadline = System.nanoTime() + timeout.toNanos();
        @Nullable HttpResponse<@Nullable Path> response = null;
        try {
            while (response == null) {
                final long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    throw new TimeoutException();
                }
                try {
                    response = future.get(Math.min(remaining, PROGRESS_INTERVAL.toNanos()), TimeUnit.NANOSECONDS);
                } catch (final TimeoutException e) {
                    if (deadline - System.nanoTime() > 0) {
                        final long total = expected.get();
                        this.logger.info("Still downloading %s: %s%s".formatted(
                            displayName, formatBytes(received.get()), total < 0 ? "" : " of " + formatBytes(total)));
                    }
                }
            }
        } catch (final TimeoutException e) {
            future.cancel(true);
            // A slow transfer that used the whole time limit; retrying would likely take as long
            return new Failure("timed out after " + timeout.toSeconds() + "s", false);
        } catch (final InterruptedException e) {
            future.cancel(true);
            throw Util.rethrow(e);
        } catch (final ExecutionException e) {
            final Throwable cause = e.getCause();
            if (cause instanceof SizeLimitExceededException) {
                return new Failure(cause.getMessage(), false);
            }
            if (cause instanceof IOException) {
                // Connection failures and the request (response headers) timeout
                return new Failure(cause.toString(), true);
            }
            throw Util.rethrow(cause);
        }
        final int status = response.statusCode();
        if (status != 200) {
            return new Failure("response code " + status, status >= 500 || status == 429);
        }
        if (response.body() == null) {
            return new Failure("larger than " + maxSize + " bytes", false);
        }
        return null;
    }

    private static void sleep(final Duration duration) {
        try {
            Thread.sleep(duration.toMillis());
        } catch (final InterruptedException e) {
            throw Util.rethrow(e);
        }
    }

    static String formatBytes(final long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return "%.1f KiB".formatted(bytes / 1024.0);
        }
        return "%.1f MiB".formatted(bytes / (1024.0 * 1024));
    }

    /**
     * Hashes of a cached file. Uses the {@link #hashesFile hashes file} when its recorded size and
     * modification time still match the file, so unchanged jars aren't re-hashed on every start.
     */
    private static FileWithHashes cachedHashes(final Path file) throws IOException {
        final Path hashesFile = hashesFile(file);
        if (Files.isRegularFile(hashesFile)) {
            try {
                final String[] parts = Files.readString(hashesFile).trim().split(" ");
                if (parts.length == 4
                    && Long.parseLong(parts[0]) == Files.size(file)
                    && Long.parseLong(parts[1]) == Files.getLastModifiedTime(file).toMillis()) {
                    return new FileWithHashes(file, HashResult.fromHexString(parts[2]), HashResult.fromHexString(parts[3]));
                }
            } catch (final IOException | RuntimeException ignored) {
                // Unreadable or stale: fall through and re-hash
            }
        }
        final FileWithHashes result = withHashes(file);
        writeHashes(file, result);
        return result;
    }

    private static void writeHashes(final Path file, final FileWithHashes hashes) throws IOException {
        final String line = Files.size(file) + " " + Files.getLastModifiedTime(file).toMillis()
            + " " + hashes.sha256().asHexString() + " " + hashes.sha1().asHexString() + "\n";
        final Path hashesFile = hashesFile(file);
        final Path tmp = hashesFile.resolveSibling(hashesFile.getFileName() + "." + UUID.randomUUID() + TMP_SUFFIX);
        try {
            Files.writeString(tmp, line);
            moveIntoPlace(tmp, hashesFile);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    static Path hashesFile(final Path f) {
        return f.resolveSibling(f.getFileName().toString() + ".hashes.txt");
    }

    private static void moveIntoPlace(final Path source, final Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (final AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static Object lockFor(final Path file) {
        return FILE_LOCKS.computeIfAbsent(file.toAbsolutePath().normalize(), $ -> new Object());
    }

    static Path lockFile(final Path f) {
        return f.resolveSibling(f.getFileName().toString() + ".lock");
    }

    /**
     * Takes an exclusive lock on {@code lockFile}, shared with other processes using the same
     * cache. Retries on {@link OverlappingFileLockException}, which happens when another copy of
     * gremlin in this JVM (e.g. relocated into another plugin) holds the lock.
     */
    private static FileChannel acquireFileLock(final Path lockFile) throws IOException {
        final FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            final long deadline = System.nanoTime() + LOCK_TIMEOUT.toNanos();
            while (true) {
                try {
                    channel.lock();
                    return channel;
                } catch (final OverlappingFileLockException e) {
                    if (System.nanoTime() > deadline) {
                        throw new IOException("Timed out waiting for lock on " + lockFile, e);
                    }
                    Thread.sleep(50);
                }
            }
        } catch (final IOException | RuntimeException e) {
            channel.close();
            throw e;
        } catch (final InterruptedException e) {
            channel.close();
            throw Util.rethrow(e);
        }
    }

    private static FileWithHashes withHashes(final Path file) throws IOException {
        final var hashes = MULTI_HASHER.hashFile(file);
        return new FileWithHashes(file, hashes.hash(HashingAlgorithm.SHA256), hashes.hash(HashingAlgorithm.SHA1));
    }

    private record FileWithHashes(Path path, HashResult sha256, HashResult sha1) {}

    private static String nonUniqueSnapshotIfSnapshot(final String version) {
        final Matcher matcher = UNIQUE_SNAPSHOT.matcher(version);
        if (matcher.matches()) {
            final String timestamp = matcher.group(1);
            return version.replace(timestamp, "SNAPSHOT");
        }
        return version;
    }

    private static void writeLastUsed(final Path f) {
        final Path file = lastUsedFile(f);
        try {
            if (Files.isRegularFile(file)
                && System.currentTimeMillis() - Files.getLastModifiedTime(file).toMillis() < LAST_USED_RESOLUTION.toMillis()) {
                return; // recent enough, skip the write
            }
            Files.writeString(file, String.valueOf(System.currentTimeMillis()));
        } catch (final IOException ex) {
            throw Util.rethrow(ex);
        }
    }

    static Path lastUsedFile(final Path f) {
        return f.resolveSibling(f.getFileName().toString() + ".last-used.txt");
    }

    static long lastUsed(final Path f) {
        final Path file = lastUsedFile(f);
        if (!Files.isRegularFile(file)) {
            return -1;
        }
        try {
            return Long.parseLong(Files.readString(file));
        } catch (final Exception e) {
            throw Util.rethrow(e);
        }
    }

    private ExecutorService makeExecutor() {
        return Executors.newFixedThreadPool(
            Math.min(4, Runtime.getRuntime().availableProcessors()),
            new ResolverThreadFactory(this.logger)
        );
    }

    private record ClassLoaderIsolatedJarProcessorProvider(URLClassLoader loader, Constructor<?> processorConstructor) {
        JarProcessor processor(final Object config) {
            try {
                return new IsolatedProcessor(this.processorConstructor.newInstance(config));
            } catch (final Exception e) {
                throw Util.rethrow(e);
            }
        }

        private record IsolatedProcessor(Object processor) implements JarProcessor {
            @Override
            public @Nullable String cacheKey() {
                try {
                    final Method mth = this.processor.getClass().getDeclaredMethod("cacheKey");
                    return (String) mth.invoke(this.processor);
                } catch (final InvocationTargetException e) {
                    throw Util.rethrow(e.getCause());
                } catch (final ReflectiveOperationException e) {
                    throw Util.rethrow(e);
                }
            }

            @Override
            public void process(final Path input, final Path output) {
                try {
                    final Method mth = this.processor.getClass().getDeclaredMethod("process", Path.class, Path.class);
                    mth.invoke(this.processor, input, output);
                } catch (final InvocationTargetException e) {
                    throw Util.rethrow(e.getCause());
                } catch (final ReflectiveOperationException e) {
                    throw Util.rethrow(e);
                }
            }
        }
    }

    private static final class DownloadStats {
        final long startNanos = System.nanoTime();
        final AtomicInteger files = new AtomicInteger();
        final AtomicLong bytes = new AtomicLong();
    }

    private static final class SizeLimitExceededException extends IOException {
        SizeLimitExceededException(final long limit) {
            super("larger than " + limit + " bytes");
        }
    }

    /**
     * Delegates to another subscriber, counting bytes into {@code received} and cancelling the
     * transfer once more than {@code limit} bytes have arrived.
     */
    private static final class LimitingSubscriber implements HttpResponse.BodySubscriber<@Nullable Path> {
        private final HttpResponse.BodySubscriber<Path> delegate;
        private final long limit;
        private final AtomicLong received;
        private boolean failed;
        private Flow.@Nullable Subscription subscription;

        LimitingSubscriber(final HttpResponse.BodySubscriber<Path> delegate, final long limit, final AtomicLong received) {
            this.delegate = delegate;
            this.limit = limit;
            this.received = received;
        }

        @Override
        public CompletionStage<@Nullable Path> getBody() {
            return this.delegate.getBody().thenApply(p -> p);
        }

        @Override
        public void onSubscribe(final Flow.Subscription subscription) {
            this.subscription = subscription;
            this.delegate.onSubscribe(subscription);
        }

        @Override
        public void onNext(final List<ByteBuffer> item) {
            if (this.failed) {
                return;
            }
            long total = 0;
            for (final ByteBuffer buf : item) {
                total += buf.remaining();
            }
            if (this.received.addAndGet(total) > this.limit) {
                this.failed = true;
                if (this.subscription != null) {
                    this.subscription.cancel();
                }
                // Closes the file and completes the body exceptionally
                this.delegate.onError(new SizeLimitExceededException(this.limit));
                return;
            }
            this.delegate.onNext(item);
        }

        @Override
        public void onError(final Throwable throwable) {
            if (!this.failed) {
                this.delegate.onError(throwable);
            }
        }

        @Override
        public void onComplete() {
            if (!this.failed) {
                this.delegate.onComplete();
            }
        }
    }

    private static final class ResolverThreadFactory implements ThreadFactory {
        private static final AtomicInteger poolNumber = new AtomicInteger(1);
        private final AtomicInteger threadNumber = new AtomicInteger(1);
        private final String namePrefix;
        private final GremlinLogger logger;

        ResolverThreadFactory(final GremlinLogger logger) {
            this.namePrefix = DependencyResolver.class.getSimpleName() + "-pool-" + poolNumber.getAndIncrement() + "-thread-";
            this.logger = logger;
        }

        @Override
        public Thread newThread(final Runnable runnable) {
            final Thread thr = new Thread(
                null,
                runnable,
                this.namePrefix + this.threadNumber.getAndIncrement(),
                0
            );
            thr.setDaemon(true);
            thr.setPriority(Thread.NORM_PRIORITY);
            thr.setUncaughtExceptionHandler((thread, throwable) -> this.logger.warn("Uncaught exception on thread " + thread.getName(), throwable));
            return thr;
        }
    }

}
