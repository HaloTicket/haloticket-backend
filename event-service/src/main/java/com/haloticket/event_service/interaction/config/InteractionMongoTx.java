package com.haloticket.event_service.interaction.config;

import com.mongodb.MongoException;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.function.Supplier;

/**
 * Bao bọc {@link MongoTransactionManager} trong một helper nội bộ mà KHÔNG đăng ký bean
 * {@code PlatformTransactionManager} riêng (tránh làm hỏng cơ chế tự chọn JPA TransactionManager cho {@code @Transactional}).
 * Kiểm tra một lần từ lệnh {@code hello} của MongoDB xem có replica set hoặc {@code mongos} hay không;
 * Lỗi ghi đồng thời được thử lại trong giao dịch mới. Các lỗi khác được trả về nguyên vẹn, không chạy lại ngoài giao dịch.
 */
@Component
@Slf4j
public class InteractionMongoTx {

    private final MongoDatabaseFactory databaseFactory;
    private final TransactionTemplate transactionTemplate;
    private volatile Boolean transactionsSupported;

    public InteractionMongoTx() {
        this.databaseFactory = null;
        this.transactionTemplate = null;
        this.transactionsSupported = Boolean.FALSE;
    }

    @Autowired
    public InteractionMongoTx(ObjectProvider<MongoDatabaseFactory> databaseFactoryProvider) {
        MongoDatabaseFactory factory = databaseFactoryProvider != null ? databaseFactoryProvider.getIfAvailable() : null;
        this.databaseFactory = factory;
        if (factory != null) {
            this.transactionTemplate = new TransactionTemplate(new MongoTransactionManager(factory));
            this.transactionsSupported = probeTransactionsSupported(factory);
        } else {
            this.transactionTemplate = null;
            this.transactionsSupported = Boolean.FALSE;
        }
    }

    InteractionMongoTx(MongoDatabaseFactory databaseFactory, TransactionTemplate transactionTemplate) {
        this.databaseFactory = databaseFactory;
        this.transactionTemplate = transactionTemplate;
        this.transactionsSupported = databaseFactory != null
                ? probeTransactionsSupported(databaseFactory)
                : Boolean.FALSE;
    }

    public <T> T execute(Supplier<T> action) {
        if (transactionTemplate == null || !isTransactionsSupported()) {
            return action.get();
        }
        boolean joinsTransaction = TransactionSynchronizationManager.hasResource(databaseFactory);
        for (int attempt = 1; ; attempt++) {
            try {
                return transactionTemplate.execute(status -> action.get());
            } catch (RuntimeException failure) {
                if (joinsTransaction || attempt >= 3 || !isWriteConflict(failure)) throw failure;
            }
        }
    }

    public void run(Runnable action) {
        execute(() -> {
            action.run();
            return null;
        });
    }

    boolean isTransactionsSupported() {
        Boolean cached = this.transactionsSupported;
        if (cached != null) {
            return cached;
        }
        if (databaseFactory == null) {
            this.transactionsSupported = Boolean.FALSE;
            return false;
        }
        synchronized (this) {
            if (this.transactionsSupported != null) {
                return this.transactionsSupported;
            }
            Boolean probed = probeTransactionsSupported(databaseFactory);
            if (probed != null) {
                this.transactionsSupported = probed;
                return probed;
            }
            return false;
        }
    }

    private static Boolean probeTransactionsSupported(MongoDatabaseFactory factory) {
        try {
            Document hello = factory.getMongoDatabase().runCommand(new Document("hello", 1));
            if (hello == null) {
                return Boolean.FALSE;
            }
            return hello.containsKey("setName") || "isdbgrid".equals(hello.getString("msg"));
        } catch (RuntimeException ex) {
            log.debug("Không thể kiểm tra hỗ trợ transaction MongoDB qua hello: {}", ex.getMessage());
            return null;
        }
    }

    public static boolean isWriteConflict(Throwable ex) {
        Throwable cur = ex;
        while (cur != null) {
            if (cur instanceof MongoException me
                    && (me.getCode() == 112 || me.hasErrorLabel(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL))) {
                return true;
            }
            String message = cur.getMessage();
            if (message != null && (message.contains("WriteConflict") || message.contains("TransientTransactionError"))) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }
}
