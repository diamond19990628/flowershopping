package com.web.flowershopping.Service;

import java.time.Duration;
import java.util.List;
import java.util.function.Supplier;

import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.web.flowershopping.Entity.Product;

@Component
public class ProductListCache {
    private record Key(int category, int flag) {}

    private final Cache<Key, List<Product>> lists = Caffeine.newBuilder()
            .maximumSize(256)
            .expireAfterWrite(Duration.ofSeconds(15))
            .build();

    public List<Product> get(int category, int flag, Supplier<List<Product>> load) {
        return lists.get(new Key(category, flag), key -> List.copyOf(load.get()));
    }

    // 提交前清缓存会让其他请求再次读入旧数据。
    public void invalidateAfterCommit() {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            lists.invalidateAll();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                lists.invalidateAll();
            }
        });
    }
}
