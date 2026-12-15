/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */


package me.ahoo.cosid.spring.data.jdbc;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertThrows;

import me.ahoo.cosid.accessor.CosId;
import me.ahoo.cosid.runtime.CosIdRuntime;
import me.ahoo.cosid.runtime.GeneratorSpec;
import me.ahoo.cosid.runtime.RuntimeSpec;
import me.ahoo.cosid.store.tck.internal.TestRuntimes;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.annotation.Id;
import org.springframework.data.jdbc.core.mapping.JdbcMappingContext;
import org.springframework.data.jdbc.repository.config.AbstractJdbcConfiguration;
import org.springframework.data.jdbc.repository.config.EnableJdbcRepositories;
import org.springframework.data.relational.core.mapping.Table;
import org.springframework.data.repository.CrudRepository;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcOperations;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.transaction.TransactionManager;

import java.math.BigDecimal;
import java.util.UUID;

/** Spring Data JDBC repositories on H2 with the callback: {@code @Id} and {@code @CosId} ids are filled on insert. */
class CosIdBeforeConvertCallbackTest {
    static final String UUID_GEN = "uuid";
    static CosIdRuntime runtime;
    static AnnotationConfigApplicationContext context;

    public static class Account {
        @Id
        private Long id;
        private String name;

        public Account(String name) {
            this.name = name;
        }

        public Long getId() {
            return id;
        }

        public void setId(Long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }
    }

    public record Ticket(@Id String id, String name) {
        public Ticket withId(String id) {
            return new Ticket(id, name);
        }
    }

    public static class Invoice {
        @Id
        @CosId(TestRuntimes.ORDER)
        private long id;
        private int seat;

        public long getId() {
            return id;
        }

        public void setId(long id) {
            this.id = id;
        }

        public int getSeat() {
            return seat;
        }
    }

    public static class Seat {
        @Id
        private Integer id;

        public Integer getId() {
            return id;
        }

        public void setId(Integer id) {
            this.id = id;
        }
    }

    @Table("ORDERS")
    public record Order(@Id @CosId(TestRuntimes.ORDER) Long id, String name) {
    }

    public record UuidOrder(@Id @CosId(UUID_GEN) UUID id, String name) {
    }

    public static class Token {
        @Id
        private UUID id;

        public UUID getId() {
            return id;
        }

        public void setId(UUID id) {
            this.id = id;
        }
    }

    public static class DecimalId {
        @Id
        private BigDecimal id;

        public BigDecimal getId() {
            return id;
        }
    }

    public static class NoId {
        private String name;

        public String getName() {
            return name;
        }
    }

    public interface Accounts extends CrudRepository<Account, Long> {
    }

    public interface Tickets extends CrudRepository<Ticket, String> {
    }

    public interface Invoices extends CrudRepository<Invoice, Long> {
    }

    public interface Orders extends CrudRepository<Order, Long> {
    }

    @Configuration(proxyBeanMethods = false)
    @EnableJdbcRepositories(considerNestedRepositories = true, basePackageClasses = CosIdBeforeConvertCallbackTest.class)
    static class JdbcConfig extends AbstractJdbcConfiguration {
        @Bean
        EmbeddedDatabase dataSource() {
            return new EmbeddedDatabaseBuilder().setType(EmbeddedDatabaseType.H2).generateUniqueName(true)
                .addScript("classpath:jdbc/schema.sql").build();
        }

        @Bean
        NamedParameterJdbcOperations namedParameterJdbcOperations(EmbeddedDatabase dataSource) {
            return new NamedParameterJdbcTemplate(dataSource);
        }

        @Bean
        TransactionManager transactionManager(EmbeddedDatabase dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        @Bean
        CosIdBeforeConvertCallback cosIdBeforeConvertCallback(JdbcMappingContext mappingContext) {
            return new CosIdBeforeConvertCallback(runtime, mappingContext);
        }
    }

    @BeforeAll
    static void start() {
        RuntimeSpec spec = TestRuntimes.spec("data-jdbc").toBuilder()
            .generator(UUID_GEN, GeneratorSpec.UuidV7.builder().build())
            .build();
        runtime = CosIdRuntime.start(spec, TestRuntimes.options());
        context = new AnnotationConfigApplicationContext(JdbcConfig.class);
    }

    @AfterAll
    static void close() {
        context.close();
        runtime.close();
    }

    @Test
    void idPropertyFromTheDefaultGenerator() {
        Account saved = context.getBean(Accounts.class).save(new Account("alice"));
        assertThat(saved.getId(), greaterThan(0L));
        assertThat(context.getBean(Accounts.class).findById(saved.getId()).orElseThrow().getName(), is("alice"));
    }

    @Test
    void immutableAggregateComesBackFilled() {
        Ticket saved = context.getBean(Tickets.class).save(new Ticket(null, "t"));
        assertThat(saved.id(), matchesPattern("\\d+"));
        assertThat(context.getBean(Tickets.class).existsById(saved.id()), is(true));
    }

    @Test
    void cosIdTakesPrecedence() {
        Invoices invoices = context.getBean(Invoices.class);
        long before = invoices.count();
        Invoice saved = invoices.save(new Invoice());
        assertThat(saved.getId(), greaterThan(0L));
        assertThat(runtime.get(TestRuntimes.ORDER, me.ahoo.cosid.codec.IdCodec.class).encode(saved.getId()), startsWith("O"));
        assertThat(invoices.count(), is(before + 1));
    }

    @Test
    void recordWithCosIdOnIdPropertyIsPopulated() {
        Orders orders = context.getBean(Orders.class);
        Order saved = orders.save(new Order(null, "first"));
        assertThat(saved.id(), greaterThan(0L));
        assertThat(runtime.get(TestRuntimes.ORDER, me.ahoo.cosid.codec.IdCodec.class).encode(saved.id()), startsWith("O"));
        assertThat(orders.findById(saved.id()).orElseThrow().name(), is("first"));

        CosIdBeforeConvertCallback callback = context.getBean(CosIdBeforeConvertCallback.class);
        Order existing = new Order(99L, "set");
        assertThat(callback.onBeforeConvert(existing), sameInstance(existing));
    }

    @Test
    void uuidIdFieldUsesUuidV7Generator() {
        CosIdBeforeConvertCallback callback = context.getBean(CosIdBeforeConvertCallback.class);
        UuidOrder filled = (UuidOrder) callback.onBeforeConvert(new UuidOrder(null, "u"));
        assertThat(filled.id(), notNullValue());
        assertThat(filled.id().version(), is(7));
        assertThat(filled.name(), is("u"));
        assertThat(callback.onBeforeConvert(filled), sameInstance(filled));

        JdbcMappingContext mappingContext = context.getBean(JdbcMappingContext.class);
        Token token = (Token) new CosIdBeforeConvertCallback(runtime, mappingContext, UUID_GEN).onBeforeConvert(new Token());
        assertThat(token.getId(), notNullValue());
        assertThat(token.getId().version(), is(7));

        IllegalStateException wrongGenerator = assertThrows(IllegalStateException.class, () -> callback.onBeforeConvert(new Token()));
        assertThat(wrongGenerator.getMessage(), containsString("not a UuidV7Generator"));
    }

    @Test
    void setIdsAndOtherTypesAreLeftAlone() {
        CosIdBeforeConvertCallback callback = context.getBean(CosIdBeforeConvertCallback.class);
        Account account = new Account("set");
        account.setId(7L);
        assertThat(callback.onBeforeConvert(account), sameInstance(account));
        assertThat(account.getId(), is(7L));
        DecimalId decimal = new DecimalId();
        assertThat(callback.onBeforeConvert(decimal), sameInstance(decimal));
        NoId noId = new NoId();
        assertThat(callback.onBeforeConvert(noId), sameInstance(noId));
    }

    @Test
    void intIdAndNamedGenerator() {
        JdbcMappingContext mappingContext = context.getBean(JdbcMappingContext.class);
        Seat seat = (Seat) new CosIdBeforeConvertCallback(runtime, mappingContext, TestRuntimes.ORDER).onBeforeConvert(new Seat());
        assertThat(seat.getId(), not(is((Integer) null)));
        Ticket ticket = (Ticket) new CosIdBeforeConvertCallback(runtime, mappingContext, TestRuntimes.BILL).onBeforeConvert(new Ticket("", "b"));
        assertThat(ticket.id(), matchesPattern("\\d{14}"));
    }
}
