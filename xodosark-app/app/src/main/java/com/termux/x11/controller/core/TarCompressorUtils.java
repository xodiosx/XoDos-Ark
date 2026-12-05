package com.termux.x11.controller.core;

import android.content.Context;
import android.net.Uri;

import java.io.File;

public abstract class TarCompressorUtils {
    public enum Type {XZ, ZSTD}

    public static void compress(Type type, File file, File destination) {
    }

    public static void compress(Type type, File file, File destination, int level) {
    }

    public static void compress(Type type, File[] files, File destination, int level) {
    }

    public static boolean extract(Type type, Context context, String assetFile, File destination) {
        return true;
    }

    public static boolean extract(Type type, Context context, String assetFile, File destination, OnExtractFileListener onExtractFileListener) {
        return true;
    }

    public static boolean extract(Type type, Context context, Uri source, File destination) {
        return true;
    }

    public static boolean extract(Type type, Context context, Uri source, File destination, OnExtractFileListener onExtractFileListener) {
        return true;
    }

    public static boolean extract(Type type, File source, File destination) {
        return true;
    }

    public static boolean extract(Type type, File source, File destination, OnExtractFileListener onExtractFileListener) {
        return true;
    }
}
