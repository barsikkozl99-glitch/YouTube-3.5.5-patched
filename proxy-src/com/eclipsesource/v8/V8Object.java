package com.eclipsesource.v8;

public class V8Object extends V8Value {
    public V8Object add(String key, String value) { return this; }
    public V8Object addUndefined(String key) { return this; }
    public int getType(String key) { return 0; }
    public String getString(String key) { return null; }
    public V8Object registerJavaMethod(JavaCallback callback, String jsFunctionName) { return this; }
    public V8Object registerJavaMethod(JavaVoidCallback callback, String jsFunctionName) { return this; }
}
