package com.lan4jn.file.config;

import org.springframework.beans.factory.support.DefaultSingletonBeanRegistry;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.IOException;
import java.time.Duration;

/** Acquires the Server's exclusive SQLite file lease before creating the application datasource. */
public final class SqliteStorageStartupLease implements ApplicationContextInitializer<ConfigurableApplicationContext> {
    private static final Duration STARTUP_WAIT = Duration.ofSeconds(30);
    private static final String LEASE_BEAN = SqliteStorageStartupLease.class.getName();

    @Override
    public void initialize(ConfigurableApplicationContext context) {
        context.addBeanFactoryPostProcessor(factory -> {
            String url = SqliteStorageLease.configuredUrl(context.getEnvironment());
            if (url == null || !url.trim().regionMatches(true, 0, "jdbc:sqlite:", 0, "jdbc:sqlite:".length())) {
                return;
            }
            if (!(factory instanceof DefaultSingletonBeanRegistry registry)) {
                throw new IllegalStateException("无法为 SQLite 注册进程租约");
            }
            // Registered before datasource/JPA construction, and destroyed after them (reverse order).
            SqliteStorageLease lease = awaitLease(url);
            registry.registerDisposableBean(LEASE_BEAN, lease::close);
        });
    }

    private SqliteStorageLease awaitLease(String url) {
        long started = System.nanoTime();
        try {
            do {
                SqliteStorageLease lease = SqliteStorageLease.tryAcquire(url);
                if (lease != null) {
                    return lease;
                }
                Thread.sleep(100);
            } while (System.nanoTime() - started < STARTUP_WAIT.toNanos());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待 SQLite 进程租约时被中断", e);
        } catch (IOException e) {
            throw new IllegalStateException("无法取得 SQLite 进程租约", e);
        }
        throw new IllegalStateException("SQLite 正由另一 Server 进程使用，请关闭重复实例后重试");
    }
}
