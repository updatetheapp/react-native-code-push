package com.microsoft.codepush.react;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.Arrays;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

public class FileUtils {

    private static final int WRITE_BUFFER_SIZE = 1024 * 8;

    public static void copyDirectoryContents(String sourceDirectoryPath, String destinationDirectoryPath) throws IOException {
        File sourceDir = new File(sourceDirectoryPath);
        File destDir = new File(destinationDirectoryPath);
        if (!destDir.exists()) {
            destDir.mkdir();
        }

        File[] sourceFiles = sourceDir.listFiles();
        if (sourceFiles == null) {
            throw new IOException("Unable to read the folder " + sourceDirectoryPath);
        }

        for (File sourceFile : sourceFiles) {
            if (sourceFile.isDirectory()) {
                copyDirectoryContents(
                        CodePushUtils.appendPathComponent(sourceDirectoryPath, sourceFile.getName()),
                        CodePushUtils.appendPathComponent(destinationDirectoryPath, sourceFile.getName()));
            } else {
                File destFile = new File(destDir, sourceFile.getName());
                FileInputStream fromFileStream = null;
                BufferedInputStream fromBufferedStream = null;
                FileOutputStream destStream = null;
                byte[] buffer = new byte[WRITE_BUFFER_SIZE];
                try {
                    fromFileStream = new FileInputStream(sourceFile);
                    fromBufferedStream = new BufferedInputStream(fromFileStream);
                    destStream = new FileOutputStream(destFile);
                    int bytesRead;
                    while ((bytesRead = fromBufferedStream.read(buffer)) > 0) {
                        destStream.write(buffer, 0, bytesRead);
                    }
                } finally {
                    try {
                        if (fromFileStream != null) fromFileStream.close();
                        if (fromBufferedStream != null) fromBufferedStream.close();
                        if (destStream != null) destStream.close();
                    } catch (IOException e) {
                        throw new CodePushUnknownException("Error closing IO resources.", e);
                    }
                }
            }
        }
    }

    public static void deleteDirectoryAtPath(String directoryPath) {
        if (directoryPath == null) {
            CodePushUtils.log("deleteDirectoryAtPath attempted with null directoryPath");
            return;
        }
        File file = new File(directoryPath);
        if (file.exists()) {
            deleteFileOrFolderSilently(file);
        }
    }

    public static void deleteFileAtPathSilently(String path) {
        deleteFileOrFolderSilently(new File(path));
    }

    public static void deleteFileOrFolderSilently(File file) {
        if (file.isDirectory()) {
            File[] files = file.listFiles();
            // Null when the folder cannot be read. Then the delete below fails and is logged.
            if (files != null) {
                for (File fileEntry : files) {
                    if (fileEntry.isDirectory()) {
                        deleteFileOrFolderSilently(fileEntry);
                    } else {
                        fileEntry.delete();
                    }
                }
            }
        }

        if (!file.delete()) {
            CodePushUtils.log("Error deleting file " + file.getName());
        }
    }

    public static boolean fileAtPathExists(String filePath) {
        return new File(filePath).exists();
    }

    public static void moveFile(File fileToMove, String newFolderPath, String newFileName) {
        File newFolder = new File(newFolderPath);
        if (!newFolder.exists()) {
            newFolder.mkdirs();
        }

        File newFilePath = new File(newFolderPath, newFileName);
        if (!fileToMove.renameTo(newFilePath)) {
            throw new CodePushUnknownException("Unable to move file from " +
                    fileToMove.getAbsolutePath() + " to " + newFilePath.getAbsolutePath() + ".");
        }
    }

    public static String readFileToString(String filePath) throws IOException {
        FileInputStream fin = null;
        BufferedReader reader = null;
        try {
            File fl = new File(filePath);
            fin = new FileInputStream(fl);
            reader = new BufferedReader(new InputStreamReader(fin));
            StringBuilder sb = new StringBuilder();
            String line = null;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append("\n");
            }

            return sb.toString();
        } finally {
            if (reader != null) reader.close();
            if (fin != null) fin.close();
        }
    }

    static String validateFileName(String fileName, File destinationFolder) throws IOException {
        String destinationFolderCanonicalPath = destinationFolder.getCanonicalPath() + File.separator;

        File file = new File(destinationFolderCanonicalPath, fileName);
        String canonicalPath = file.getCanonicalPath();

        if (!canonicalPath.startsWith(destinationFolderCanonicalPath)) {
            throw new CodePushInvalidUpdateException("The update was refused. It has a path outside its folder: " + fileName);
        }

        return canonicalPath;
    }

    // unzipFile reads from the start and does not see that the end of the file is missing. The directory of a zip
    // is at its end. Each file must be in it, because a zip in this zip has a directory of its own.
    static void checkZipIsWhole(File file) throws IOException {
        try (ZipFile zipFile = new ZipFile(file);
             ZipInputStream zipStream = new ZipInputStream(new BufferedInputStream(new FileInputStream(file)))) {
            ZipEntry entry;
            while ((entry = zipStream.getNextEntry()) != null) {
                if (zipFile.getEntry(entry.getName()) == null) {
                    throw new IOException("The end of the zip is missing: " + entry.getName());
                }
            }
        }
    }

    // In an app for Android 14 and newer, Android throws a ZipException for such a name. Its text is the only
    // difference to the one for a damaged zip, so look at the names. Android calls createZipEntry before its check.
    static void checkZipHasNoRefusedName(File file) {
        try (ZipInputStream zipStream = new ZipInputStream(new BufferedInputStream(new FileInputStream(file))) {
            @Override
            protected ZipEntry createZipEntry(String name) {
                if (name.startsWith("/") || Arrays.asList(name.split("/")).contains("..")) {
                    throw new CodePushInvalidUpdateException("The update was refused. Android does not accept the path " + name);
                }
                return super.createZipEntry(name);
            }
        }) {
            while (zipStream.getNextEntry() != null) ;
        } catch (IOException e) {
            // The zip is damaged. The caller has the exception for it.
            CodePushUtils.log(e);
        }
    }

    public static void unzipFile(File zipFile, String destination) throws IOException {
        FileInputStream fileStream = null;
        BufferedInputStream bufferedStream = null;
        ZipInputStream zipStream = null;
        try {
            fileStream = new FileInputStream(zipFile);
            bufferedStream = new BufferedInputStream(fileStream);
            zipStream = new ZipInputStream(bufferedStream);
            ZipEntry entry;

            File destinationFolder = new File(destination);
            if (destinationFolder.exists()) {
                deleteFileOrFolderSilently(destinationFolder);
            }

            destinationFolder.mkdirs();

            byte[] buffer = new byte[WRITE_BUFFER_SIZE];
            while ((entry = zipStream.getNextEntry()) != null) {
                String fileName = validateFileName(entry.getName(), destinationFolder);
                File file = new File(fileName);
                if (entry.isDirectory()) {
                    file.mkdirs();
                } else {
                    File parent = file.getParentFile();
                    if (!parent.exists()) {
                        parent.mkdirs();
                    }

                    FileOutputStream fout = new FileOutputStream(file);
                    try {
                        int numBytesRead;
                        while ((numBytesRead = zipStream.read(buffer)) != -1) {
                            fout.write(buffer, 0, numBytesRead);
                        }
                    } finally {
                        fout.close();
                    }
                }
                long time = entry.getTime();
                if (time > 0) {
                    file.setLastModified(time);
                }
            }
        } finally {
            try {
                if (zipStream != null) zipStream.close();
                if (bufferedStream != null) bufferedStream.close();
                if (fileStream != null) fileStream.close();
            } catch (IOException e) {
                throw new CodePushUnknownException("Error closing IO resources.", e);
            }
        }
    }

    // Replaces the file only when the new content is completely on the disk. Without free space the old
    // file stays and the caller gets the exception.
    public static void writeStringToFile(String content, String filePath) throws IOException {
        File newFile = new File(filePath + ".new");
        try {
            FileOutputStream out = new FileOutputStream(newFile);
            try {
                out.write(content.getBytes());
                out.getFD().sync();
            } finally {
                out.close();
            }

            if (!newFile.renameTo(new File(filePath))) {
                throw new IOException("Unable to replace " + filePath);
            }
        } catch (IOException e) {
            newFile.delete();
            throw e;
        }
    }
}
