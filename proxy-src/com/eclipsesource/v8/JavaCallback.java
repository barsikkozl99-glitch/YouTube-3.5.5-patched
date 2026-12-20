package com.eclipsesource.v8;

public interface JavaCallback {
    Object invoke(V8Object receiver, V8Array parameters);
}
