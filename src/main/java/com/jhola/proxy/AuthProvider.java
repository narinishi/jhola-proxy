package com.jhola.proxy;

@FunctionalInterface
public interface AuthProvider {
    String get();
}