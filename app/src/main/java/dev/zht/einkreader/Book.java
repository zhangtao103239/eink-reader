package dev.zht.einkreader;

import java.util.ArrayList;
import java.util.List;

final class Book {
    String path;
    String title;
    String name;
    long size;
    long mtime;
    int offset;
    int chars;
    long lastRead;
    /** 用户自定义分组（空或 null 表示未分组） */
    String group;
    /** 分组最后修改时间戳（毫秒），多端同步时判断分组取哪一方 */
    long groupAt;
    /** 书签：全书字符偏移（升序） */
    List<Integer> bookmarks = new ArrayList<>();

    Book() {}

    Book(String path, String title, String name, long size, long mtime) {
        this.path = path;
        this.title = title;
        this.name = name;
        this.size = size;
        this.mtime = mtime;
    }

    int percent() {
        if (chars <= 0) return 0;
        long p = (long) offset * 100 / chars;
        if (p < 0) p = 0;
        if (p > 100) p = 100;
        return (int) p;
    }
}
