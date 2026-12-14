package com.dazerstudios.streamannouncement.storage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;

/**
 * Atomic file writer using temporary files and atomic moves, preserving restrictive POSIX 600 permissions.
 */
public final class AtomicFileWriter {
	private static final Set<PosixFilePermission> POSIX_600 = EnumSet.of(
			PosixFilePermission.OWNER_READ,
			PosixFilePermission.OWNER_WRITE
	);

	private AtomicFileWriter() {
	}

	public static void writeStringAtomic(Path target, String content, boolean restrictPosix600) throws IOException {
		Path parent = target.toAbsolutePath().getParent();
		if (parent != null) {
			Files.createDirectories(parent);
		}
		String fileName = target.getFileName().toString();
		Path tempFile = (parent != null ? parent : Path.of("."))
				.resolve("." + fileName + "." + UUID.randomUUID() + ".tmp");

		try {
			createRestrictedTempFile(tempFile, restrictPosix600);
			byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
			try (FileChannel channel = FileChannel.open(tempFile, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
				ByteBuffer buffer = ByteBuffer.wrap(bytes);
				while (buffer.hasRemaining()) {
					channel.write(buffer);
				}
				channel.force(true);
			}
			if (restrictPosix600) {
				applyPosix600BestEffort(tempFile);
			}
			try {
				Files.move(tempFile, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			} catch (AtomicMoveNotSupportedException e) {
				Files.move(tempFile, target, StandardCopyOption.REPLACE_EXISTING);
			}
		} finally {
			try {
				Files.deleteIfExists(tempFile);
			} catch (IOException ignored) {
				// Best-effort cleanup of temp file
			}
		}
	}

	private static void createRestrictedTempFile(Path tempFile, boolean restrictPosix600) throws IOException {
		if (restrictPosix600) {
			try {
				FileAttribute<Set<PosixFilePermission>> attr = PosixFilePermissions.asFileAttribute(POSIX_600);
				Files.createFile(tempFile, attr);
				return;
			} catch (UnsupportedOperationException ignored) {
				// Non-POSIX filesystem fallback
			}
		}
		Files.createFile(tempFile);
		if (restrictPosix600) {
			applyPosix600BestEffort(tempFile);
		}
	}

	private static void applyPosix600BestEffort(Path path) {
		try {
			Files.setPosixFilePermissions(path, POSIX_600);
		} catch (UnsupportedOperationException | IOException ignored) {
			// Best-effort on POSIX filesystems
		}
	}
}
