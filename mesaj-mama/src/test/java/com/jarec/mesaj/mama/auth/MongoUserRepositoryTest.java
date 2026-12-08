package com.jarec.mesaj.mama.auth;

import com.mongodb.MongoException;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MongoUserRepositoryTest {
    @Test
    void createsUsersAndListsAllRegisteredUsers() {
        UUID permanentUuid = UUID.randomUUID();
        Document storedUser = new Document("username", "alex").append("permanentUuid", permanentUuid.toString());
        MongoCollection<Document> collection = collection(storedUser, null);
        MongoUserRepository repository = new MongoUserRepository(database(collection));

        assertThat(repository.findOrCreate("alex")).isEqualTo(new User("alex", permanentUuid));
        assertThat(repository.listUsers()).isEqualTo(Map.of("alex", permanentUuid.toString()));
    }

    @Test
    void resolvesDuplicateUsernameInsertRaceFromTheStoredDocument() {
        UUID permanentUuid = UUID.randomUUID();
        Document storedUser = new Document("username", "alex").append("permanentUuid", permanentUuid.toString());
        MongoUserRepository repository = new MongoUserRepository(database(collection(
                storedUser, new MongoException(11000, "duplicate username"))));

        assertThat(repository.findOrCreate("alex")).isEqualTo(new User("alex", permanentUuid));
    }

    @Test
    void rethrowsDuplicateRaceWithoutWinnerAndUnrelatedMongoErrors() {
        MongoException duplicate = new MongoException(11000, "duplicate username");
        MongoUserRepository missingWinner = new MongoUserRepository(database(collection(null, duplicate)));
        MongoException unrelated = new MongoException(2, "database unavailable");
        MongoUserRepository failedRequest = new MongoUserRepository(database(collection(null, unrelated)));

        assertThatThrownBy(() -> missingWinner.findOrCreate("alex")).isSameAs(duplicate);
        assertThatThrownBy(() -> failedRequest.findOrCreate("alex")).isSameAs(unrelated);
    }

    @Test
    @SuppressWarnings("DataFlowIssue")
    void rejectsMissingDatabaseAndBlankUsername() {
        assertThatIllegalArgumentException().isThrownBy(() -> new MongoUserRepository(null));
        MongoUserRepository repository = new MongoUserRepository(database(collection(null, null)));

        assertThatIllegalArgumentException().isThrownBy(() -> repository.findOrCreate(null));
        assertThatIllegalArgumentException().isThrownBy(() -> repository.findOrCreate("  "));
    }

    @SuppressWarnings("unchecked")
    private static MongoCollection<Document> collection(Document storedUser, MongoException failure) {
        AtomicReference<Document> document = new AtomicReference<>(storedUser);
        return (MongoCollection<Document>) Proxy.newProxyInstance(
                MongoCollection.class.getClassLoader(), new Class<?>[]{MongoCollection.class},
                (_, method, _) -> switch (method.getName()) {
                    case "createIndex" -> "username_1";
                    case "findOneAndUpdate" -> {
                        if (failure != null) {
                            throw failure;
                        }
                        yield document.get();
                    }
                    case "find" -> findIterable(document.get());
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    @SuppressWarnings("unchecked")
    private static FindIterable<Document> findIterable(Document document) {
        return (FindIterable<Document>) Proxy.newProxyInstance(
                FindIterable.class.getClassLoader(), new Class<?>[]{FindIterable.class},
                (_, method, _) -> switch (method.getName()) {
                    case "first" -> document;
                    case "iterator" -> iteratorOf(document);
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    @SuppressWarnings("unchecked")
    private static MongoCursor<Document> iteratorOf(Document document) {
        List<Document> documents = new ArrayList<>();
        if (document != null) {
            documents.add(document);
        }
        return (MongoCursor<Document>) Proxy.newProxyInstance(
                MongoCursor.class.getClassLoader(), new Class<?>[]{MongoCursor.class},
                new java.lang.reflect.InvocationHandler() {
                    private int index;

                    @Override
                    public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] arguments) {
                        return switch (method.getName()) {
                            case "hasNext" -> index < documents.size();
                            case "next" -> documents.get(index++);
                            case "close" -> null;
                            default -> throw new UnsupportedOperationException(method.getName());
                        };
                    }
                });
    }

    private static MongoDatabase database(MongoCollection<Document> collection) {
        return (MongoDatabase) Proxy.newProxyInstance(
                MongoDatabase.class.getClassLoader(), new Class<?>[]{MongoDatabase.class},
                (_, method, _) -> method.getName().equals("getCollection") ? collection
                        : throwUnsupported(method.getName()));
    }

    private static Object throwUnsupported(String methodName) {
        throw new UnsupportedOperationException(methodName);
    }
}
