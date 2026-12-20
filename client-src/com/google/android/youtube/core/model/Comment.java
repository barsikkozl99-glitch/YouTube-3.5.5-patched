package com.google.android.youtube.core.model;

import java.io.Serializable;
import java.util.Date;

public final class Comment implements Serializable {
    public final String author;
    public final String content;
    public final Date publishedDate;
    public final String title;

    public Comment(String title, String content, String author, Date publishedDate) {
        this.title = title;
        this.content = content;
        this.author = author;
        this.publishedDate = publishedDate;
    }
}
