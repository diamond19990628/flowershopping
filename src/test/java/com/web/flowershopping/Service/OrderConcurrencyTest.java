package com.web.flowershopping.Service;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.Proxy;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import com.web.flowershopping.Entity.*;
import com.web.flowershopping.Mapper.*;
import com.web.flowershopping.common.Exception.ParamException;
import com.web.flowershopping.common.RabbitMQService;

class OrderConcurrencyTest {
    private JdbcTemplate db;
    private TransactionTemplate tx;
    private final OrderServiceImp service = new OrderServiceImp();
    private final AtomicInteger messages = new AtomicInteger();

    @BeforeEach
    void setup() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        db = new JdbcTemplate(source);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(source);
        var configuration = new org.apache.ibatis.session.Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        factory.setConfiguration(configuration);
        factory.setMapperLocations(new ClassPathResource("mapper/OrderMapper.xml"),
                new ClassPathResource("mapper/ShoppingCartMapper.xml"));
        var sql = new SqlSessionTemplate(factory.getObject());
        service.orderMapper = sql.getMapper(OrderMapper.class);
        service.shoppingCartMapper = sql.getMapper(ShoppingCartMapper.class);
        service.productLists = new ProductListCache();
        service.cancellation = new OrderCancellation(service.orderMapper, service.productLists);
        service.discountMapper = (DiscountMapper) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{DiscountMapper.class}, (proxy, method, args) -> List.of());
        service.rabbitMQService = new RabbitMQService() {
            @Override public void sendMessage(String orderNo) { messages.incrementAndGet(); }
        };
        db.execute("""
            CREATE TABLE product_master(product_id INT PRIMARY KEY, amount INT, status INT, product_name VARCHAR, attached_file_id INT);
            CREATE TABLE stock_master(product_id INT PRIMARY KEY, stock_count INT, version INT);
            CREATE TABLE order_master(order_id INT AUTO_INCREMENT PRIMARY KEY, order_no VARCHAR UNIQUE,
                user_id INT, total_amount INT, status_id INT, pay_status INT, delivery_type_id INT, update_time TIMESTAMP,
                delivery_address_id INT, delivery_date TIMESTAMP, create_time TIMESTAMP, requestNo VARCHAR UNIQUE);
            CREATE TABLE order_item(order_id INT, product_id INT, card_id INT, quantity INT, is_anonymous INT,
                comment VARCHAR, PRIMARY KEY(order_id,product_id,card_id));
            CREATE TABLE refund_master(out_refund_no VARCHAR UNIQUE, order_no VARCHAR, status INT,
                create_time TIMESTAMP, update_time TIMESTAMP);
            CREATE TABLE shopping_cart(user_id INT, product_id INT);
            CREATE TABLE user_master(user_id INT, nickname VARCHAR, tel VARCHAR, birthday DATE);
            CREATE TABLE delivery_type_master(delivery_type_id INT, delivery_type_name VARCHAR);
            CREATE TABLE order_status_master(status_id INT, status_name VARCHAR);
            CREATE TABLE delivery_address_master(delivery_address_id INT, user_id INT, delivery_address VARCHAR);
            CREATE TABLE attached_file_master(attached_file_id INT, attached_file_path VARCHAR);
            CREATE TABLE card_master(card_id INT, card_name VARCHAR);
            INSERT INTO product_master VALUES (1,30,1,'rose',1),(2,50,1,'lily',1);
            INSERT INTO stock_master VALUES (1,5,0),(2,2,0);
            INSERT INTO user_master(user_id) SELECT X FROM SYSTEM_RANGE(1,20);
            INSERT INTO delivery_type_master VALUES(1,'pickup');
            INSERT INTO order_status_master VALUES(0,'pending');
            INSERT INTO attached_file_master VALUES(1,'flower.jpg');
            INSERT INTO card_master VALUES(1,'card1'),(2,'card2');
            INSERT INTO shopping_cart VALUES(1,1),(1,2),(2,1);
            """);
    }

    private OrderItem line(int id, int cardId, int quantity) {
        var product = new Product();
        product.setProductId(id);
        var card = new Card();
        card.setCard_id(cardId);
        var line = new OrderItem();
        line.setProduct(product);
        line.setCard(card);
        line.setQuantity(quantity);
        line.setIs_anonymous(0);
        return line;
    }

    private Order submit(int user, String request, OrderItem... lines) {
        return tx.execute(status -> (Order) service.createOrder(List.of(lines), 1, null,
                LocalDateTime.now(), user, request).getData());
    }

    private int number(String sql) {
        return db.queryForObject(sql, Integer.class);
    }

    @Test
    void twentyBuyersCompeteForFiveUnits() throws Exception {
        var pool = Executors.newFixedThreadPool(20);
        var start = new CyclicBarrier(20);
        List<Future<Integer>> results = new ArrayList<>();
        try {
            for (int id = 1; id <= 20; id++) {
                int user = id;
                results.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    try {
                        Order result = submit(user, "request-" + user, line(1,1,1));
                        assertEquals(user, result.getUser().getUser_id());
                        assertEquals(1, result.getOrder_items().size());
                        return result.getOrder_id();
                    } catch (ParamException e) {
                        assertTrue(e.getMessage().contains("库存不足"));
                        return null;
                    }
                }));
            }
            Set<Integer> ids = new HashSet<>();
            for (var future : results) {
                Integer id = future.get(15, TimeUnit.SECONDS);
                if (id != null) assertTrue(ids.add(id));
            }
            assertEquals(5, ids.size());
            assertEquals(5, messages.get());
            assertEquals(5, number("SELECT COUNT(*) FROM order_master"));
            assertEquals(5, number("SELECT COUNT(*) FROM order_item"));
            assertEquals(0, number("SELECT stock_count FROM stock_master WHERE product_id=1"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void batchPreservesCardsAndOnlyClearsOwnersCart() {
        Order order = submit(1, "once", line(2,1,1), line(1,1,1), line(1,2,2));
        assertEquals(140, order.getTotal_amount());
        assertEquals(3, order.getOrder_items().size());
        assertEquals(2, number("SELECT stock_count FROM stock_master WHERE product_id=1"));
        assertEquals(2, number("SELECT user_id FROM shopping_cart"));
        assertThrows(ParamException.class, () -> submit(2, "once", line(1,1,1)));
        assertThrows(ParamException.class, () -> tx.executeWithoutResult(status ->
                service.cancellation.cancelUnpaid(order.getOrder_no(), 2)));
        tx.executeWithoutResult(status -> service.cancellation.cancelUnpaid(order.getOrder_no(), 1));
        tx.executeWithoutResult(status -> service.cancellation.cancelUnpaid(order.getOrder_no(), null));
        assertEquals(5, number("SELECT stock_count FROM stock_master WHERE product_id=1"));
        assertEquals(2, number("SELECT stock_count FROM stock_master WHERE product_id=2"));
        assertEquals(0, number("SELECT COUNT(*) FROM order_item"));
    }

    @Test
    void invalidQuantityOrInsufficientSecondProductRollsBack() {
        assertThrows(ParamException.class, () -> submit(1, "a"));
        for (int qty : new int[]{-1,0,Integer.MAX_VALUE}) {
            assertThrows(ParamException.class, () -> submit(1,"a",line(1,1,qty)));
        }
        assertThrows(ParamException.class, () -> submit(1,"a",line(1,1,2),line(2,1,3)));
        assertEquals(5, number("SELECT stock_count FROM stock_master WHERE product_id=1"));
        assertEquals(0, number("SELECT COUNT(*) FROM order_master"));
        assertEquals(0, messages.get());
    }

    @Test
    void paidOrderSurvivesTimeoutAndDuplicateRefundRestoresOnce() {
        Order order = submit(1, "paid", line(1,1,3));
        tx.executeWithoutResult(status -> service.changeOrderPayStatus(order.getOrder_no(), 1));
        db.update("UPDATE order_master SET status_id=2");
        tx.executeWithoutResult(status -> service.changeOrderPayStatus(order.getOrder_no(), 1));
        assertEquals(2, number("SELECT status_id FROM order_master"));
        tx.executeWithoutResult(status -> service.cancellation.cancelUnpaid(order.getOrder_no(), null));
        assertEquals(2, number("SELECT stock_count FROM stock_master WHERE product_id=1"));
        for (int i=0; i<2; i++) {
            tx.executeWithoutResult(status -> service.cancellation.refundSucceeded(order.getOrder_no(), "refund"));
        }
        assertEquals(5, number("SELECT stock_count FROM stock_master WHERE product_id=1"));
        assertEquals(1, number("SELECT COUNT(*) FROM refund_master"));
    }

    @Test
    void paymentAndTimeoutCannotBothWin() throws Exception {
        var order = submit(1, "race", line(1,1,1));
        var barrier = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var payment = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return tx.execute(status -> service.changeOrderPayStatus(order.getOrder_no(), 1));
            });
            var timeout = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                tx.executeWithoutResult(status -> service.cancellation.cancelUnpaid(order.getOrder_no(), null));
                return true;
            });
            timeout.get(10, TimeUnit.SECONDS);
            boolean paid = payment.get(10, TimeUnit.SECONDS).getStatus() == 200;
            assertEquals(paid ? 1 : 0, number("SELECT COUNT(*) FROM order_master WHERE pay_status=1"));
            assertEquals(paid ? 4 : 5, number("SELECT stock_count FROM stock_master WHERE product_id=1"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void changedPriceOrDelistedProductCannotConsumeStock() {
        assertEquals(0, service.orderMapper.deductStock(1, 1, 29));
        db.update("UPDATE product_master SET status=0 WHERE product_id=1");
        assertEquals(0, service.orderMapper.deductStock(1, 1, 30));
        assertThrows(ParamException.class, () -> submit(1, "x", line(1,1,1)));
        assertEquals(5, number("SELECT stock_count FROM stock_master WHERE product_id=1"));
    }

    @Test
    void cacheInvalidatesOnCommitOnly() {
        var cache = service.productLists;
        var loads = new AtomicInteger();
        Runnable read = () -> cache.get(1,1, () -> { loads.incrementAndGet(); return List.of(); });
        read.run();
        tx.executeWithoutResult(status -> {
            cache.invalidateAfterCommit();
            status.setRollbackOnly();
        });
        read.run();
        assertEquals(1, loads.get());
        tx.executeWithoutResult(status -> {
            cache.invalidateAfterCommit();
            read.run();
            assertEquals(1, loads.get());
        });
        read.run();
        assertEquals(2, loads.get());
    }
}
