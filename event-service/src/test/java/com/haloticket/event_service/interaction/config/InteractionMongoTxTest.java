package com.haloticket.event_service.interaction.config;

import com.mongodb.MongoCommandException;
import com.mongodb.ServerAddress;
import com.mongodb.client.MongoDatabase;
import org.bson.BsonDocument;
import org.bson.BsonInt32;
import org.bson.BsonString;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class InteractionMongoTxTest {

    @Test
    void replicaSetModePropagatesIllegalOperationWithoutRetryingOutsideTransaction() {
        MongoDatabaseFactory factory = mock(MongoDatabaseFactory.class);
        MongoDatabase db = mock(MongoDatabase.class);
        when(factory.getMongoDatabase()).thenReturn(db);
        when(db.runCommand(new Document("hello", 1))).thenReturn(new Document("setName", "rs0"));

        TransactionTemplate txTemplate = mock(TransactionTemplate.class);
        when(txTemplate.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> callback = inv.getArgument(0);
            return callback.doInTransaction(mock(TransactionStatus.class));
        });

        InteractionMongoTx mongoTx = new InteractionMongoTx(factory, txTemplate);
        assertThat(mongoTx.isTransactionsSupported()).isTrue();

        AtomicInteger attempts = new AtomicInteger();
        MongoCommandException illegalOp = new MongoCommandException(
                new BsonDocument("ok", new BsonInt32(0))
                        .append("code", new BsonInt32(20))
                        .append("codeName", new BsonString("IllegalOperation"))
                        .append("errmsg", new BsonString("IllegalOperation mid-transaction")),
                new ServerAddress("localhost", 27017));

        assertThatThrownBy(() -> mongoTx.execute(() -> {
            attempts.incrementAndGet();
            throw illegalOp;
        })).isSameAs(illegalOp);

        // Must execute ONLY once inside the transaction — never fall back and retry outside tx
        assertThat(attempts.get()).isEqualTo(1);
        verify(txTemplate, times(1)).execute(any());

        // Subsequent calls must reuse cached hello result
        mongoTx.execute(() -> "ok");
        verify(db, times(1)).runCommand(new Document("hello", 1));
    }

    @Test
    void replicaSetModePropagatesRuntimeExceptionDirectly() {
        MongoDatabaseFactory factory = mock(MongoDatabaseFactory.class);
        MongoDatabase db = mock(MongoDatabase.class);
        when(factory.getMongoDatabase()).thenReturn(db);
        when(db.runCommand(new Document("hello", 1))).thenReturn(new Document("msg", "isdbgrid"));

        TransactionTemplate txTemplate = mock(TransactionTemplate.class);
        when(txTemplate.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> callback = inv.getArgument(0);
            return callback.doInTransaction(mock(TransactionStatus.class));
        });

        InteractionMongoTx mongoTx = new InteractionMongoTx(factory, txTemplate);
        assertThat(mongoTx.isTransactionsSupported()).isTrue();

        AtomicInteger attempts = new AtomicInteger();
        assertThatThrownBy(() -> mongoTx.run(() -> {
            attempts.incrementAndGet();
            throw new IllegalStateException("Simulated IllegalOperation or write failure");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(attempts.get()).isEqualTo(1);
        verify(txTemplate, times(1)).execute(any());
    }

    @Test
    void replicaSetRetriesWriteConflictInsideAFreshTransaction() {
        MongoDatabaseFactory factory = mock(MongoDatabaseFactory.class);
        MongoDatabase db = mock(MongoDatabase.class);
        when(factory.getMongoDatabase()).thenReturn(db);
        when(db.runCommand(new Document("hello", 1))).thenReturn(new Document("setName", "rs0"));
        TransactionTemplate template = mock(TransactionTemplate.class);
        when(template.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            return callback.doInTransaction(mock(TransactionStatus.class));
        });
        var conflict = new MongoCommandException(new BsonDocument("ok", new BsonInt32(0))
                .append("code", new BsonInt32(112)).append("codeName", new BsonString("WriteConflict"))
                .append("errmsg", new BsonString("WriteConflict")), new ServerAddress());
        AtomicInteger attempts = new AtomicInteger();
        var tx = new InteractionMongoTx(factory, template);
        String result = tx.execute(() -> {
            if (attempts.incrementAndGet() == 1) throw conflict;
            return "committed";
        });
        assertThat(result).isEqualTo("committed");
        verify(template, times(2)).execute(any());
    }

    @Test
    void standaloneModeExecutesActionDirectlyOnce() {
        MongoDatabaseFactory factory = mock(MongoDatabaseFactory.class);
        MongoDatabase db = mock(MongoDatabase.class);
        when(factory.getMongoDatabase()).thenReturn(db);
        when(db.runCommand(new Document("hello", 1))).thenReturn(new Document("ok", 1.0));

        TransactionTemplate txTemplate = mock(TransactionTemplate.class);
        InteractionMongoTx mongoTx = new InteractionMongoTx(factory, txTemplate);

        assertThat(mongoTx.isTransactionsSupported()).isFalse();

        AtomicInteger attempts = new AtomicInteger();
        String result = mongoTx.execute(() -> {
            attempts.incrementAndGet();
            return "standalone-ok";
        });

        assertThat(result).isEqualTo("standalone-ok");
        assertThat(attempts.get()).isEqualTo(1);
        verifyNoInteractions(txTemplate);
    }
}
