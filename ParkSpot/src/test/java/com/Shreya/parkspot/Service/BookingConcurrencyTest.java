package com.Shreya.parkspot.Service;

import com.Shreya.parkspot.Entity.*;
import com.Shreya.parkspot.config.SlotBroadcaster;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

@SpringBootTest
@ActiveProfiles("test")
class BookingConcurrencyTest {

    @Autowired BookingService bookingService;
    @Autowired StringRedisTemplate redisTemplate;
    @Autowired TransactionTemplate txTemplate;
    @Autowired EntityManager em;

    @MockitoBean SlotBroadcaster broadcaster;   // websocket nahi chahiye
    @MockitoBean PricingService pricing;        // fixed price

    static final int THREADS = 50;

    UUID slotId;
    UUID userId;
    List<UUID> vehicleIds = new ArrayList<>();

    @BeforeEach
    void setUpData() {
        when(pricing.priceFor(any(), any(), anyInt())).thenReturn(BigDecimal.TEN);

        // purane locks saaf (pichli run ke bache hue)
        Set<String> oldLocks = redisTemplate.keys("lock:*");
        if (oldLocks != null && !oldLocks.isEmpty()) {
            redisTemplate.delete(oldLocks);
        }

        vehicleIds.clear();

        txTemplate.executeWithoutResult(status -> {
            VehicleType car = new VehicleType();
            car.setName("car");
            car.setPrice(BigDecimal.TEN);
            em.persist(car);

            Building building = new Building();
            building.setName("Test Mall");
            building.setCity("Bhopal");
            building.setType("mall");

            Floor floor = new Floor();
            floor.setLabel("B1");
            floor.setTotalSlots(1);
            floor.setBuilding(building);

            Slot slot = new Slot();
            slot.setSlotCode("A1");
            slot.setVehicleType("car");
            slot.setStatus("free");
            slot.setFloor(floor);

            floor.setSlots(List.of(slot));
            building.setFloors(List.of(floor));
            em.persist(building);          // cascade se floor + slot bhi save honge

            User user = new User();
            user.setName("Test User");
            user.setEmail("test" + UUID.randomUUID() + "@mail.com");
            user.setPasswordHash("x");
            user.setPhone("9999999999");
            em.persist(user);

            for (int i = 0; i < THREADS; i++) {
                Vehicle v = new Vehicle();
                v.setType("car");
                v.setName("Car" + i);
                v.setNumber("MP09AB" + String.format("%04d", i));
                v.setRemoved(false);
                v.setUser(user);
                em.persist(v);
                vehicleIds.add(v.getId());
            }

            slotId = slot.getId();
            userId = user.getId();
        });
    }

    @Test
    void fiftyThreads_sameSlot_exactlyOneSucceeds() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        CountDownLatch ready = new CountDownLatch(THREADS);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger success = new AtomicInteger();
        List<String> errors = Collections.synchronizedList(new ArrayList<>());

        for (int i = 0; i < THREADS; i++) {
            UUID vehicleId = vehicleIds.get(i);
            pool.submit(() -> {
                ready.countDown();
                try {
                    go.await();   // sab threads ek saath chhootenge
                    bookingService.bookSlot(slotId, userId, vehicleId, 60);
                    success.incrementAndGet();
                } catch (Exception e) {
                    errors.add(e.getMessage());
                }
            });
        }

        ready.await();
        go.countDown();
        pool.shutdown();
        assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS), "threads time par khatam nahi hue");

        System.out.println("Success: " + success.get());
        System.out.println("Failures: " + errors.size());
        errors.stream().distinct().forEach(e -> System.out.println("  - " + e));

        assertEquals(1, success.get(), "exactly 1 booking honi chahiye");
        assertEquals(THREADS - 1, errors.size(), "baaki 49 fail hone chahiye");
    }
}