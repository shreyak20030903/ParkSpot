package com.Shreya.parkspot.Service;

import com.Shreya.parkspot.Entity.*;
import com.Shreya.parkspot.Repository.*;
import com.Shreya.parkspot.config.SlotBroadcaster;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class BookingServiceTest {

    @Mock SlotRepository slotRepo;
    @Mock BookingRepository bookingRepo;
    @Mock VehicleRepository vehicleRepo;
    @Mock VehicleTypeRepository vehicleTypeRepo;
    @Mock StringRedisTemplate redisTemplate;
    @Mock ValueOperations<String, String> valueOps;
    @Mock SlotBroadcaster broadcaster;
    @Mock TransactionTemplate txTemplate;
    @Mock PricingService pricing;

    @Mock Vehicle vehicle;
    @Mock User user;
    @Mock Slot slot;
    @Mock Floor floor;
    @Mock Building building;
    @Mock VehicleType vehicleType;

    @InjectMocks BookingService service;

    UUID slotId = UUID.randomUUID();
    UUID userId = UUID.randomUUID();
    UUID vehicleId = UUID.randomUUID();
    UUID buildingId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        // Redis lock: by default sab locks mil jaate hain
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);

        // Transaction: callback ko seedha chala do
        when(txTemplate.execute(any())).thenAnswer(inv -> {
            TransactionCallback<?> cb = inv.getArgument(0);
            return cb.doInTransaction(null);
        });

        // Happy-path data
        when(vehicleRepo.findById(vehicleId)).thenReturn(Optional.of(vehicle));
        when(vehicle.isRemoved()).thenReturn(false);
        when(vehicle.getUser()).thenReturn(user);
        when(user.getId()).thenReturn(userId);
        when(vehicle.getName()).thenReturn("Swift");
        when(vehicle.getType()).thenReturn("car");
        when(bookingRepo.findFirstByVehicle_IdAndStatus(vehicleId, "active")).thenReturn(Optional.empty());

        when(slotRepo.findById(slotId)).thenReturn(Optional.of(slot));
        when(slot.getStatus()).thenReturn("free");
        when(slot.getVehicleType()).thenReturn("car");
        when(slot.getFloor()).thenReturn(floor);
        when(floor.getBuilding()).thenReturn(building);
        when(building.getId()).thenReturn(buildingId);

        when(pricing.priceFor(building, "car", 60)).thenReturn(new BigDecimal("50"));
        when(vehicleTypeRepo.findByName("car")).thenReturn(Optional.of(vehicleType));
        when(bookingRepo.save(any(Booking.class))).thenAnswer(i -> i.getArgument(0));
    }

    // ---------- bookSlot ----------

    @Test
    void bookSlot_success_createsActiveBookingAndMarksSlotBooked() {
        Booking result = service.bookSlot(slotId, userId, vehicleId, 60);

        assertEquals("active", result.getStatus());
        assertEquals(new BigDecimal("50"), result.getPrice());
        verify(slot).setStatus("booked");
        verify(broadcaster).buildingChanged(buildingId);
    }

    @Test
    void bookSlot_whenSlotLockBusy_throwsAndSavesNothing() {
        when(valueOps.setIfAbsent(eq("lock:slot:" + slotId), anyString(), any(Duration.class)))
                .thenReturn(false);

        RuntimeException ex = assertThrows(RuntimeException.class,
                () -> service.bookSlot(slotId, userId, vehicleId, 60));

        assertTrue(ex.getMessage().contains("Someone else is booking"));
        verify(bookingRepo, never()).save(any());
    }

    @Test
    void bookSlot_whenVehicleLockBusy_releasesSlotLock() {
        when(valueOps.setIfAbsent(eq("lock:vehicle:" + vehicleId), anyString(), any(Duration.class)))
                .thenReturn(false);

        assertThrows(RuntimeException.class,
                () -> service.bookSlot(slotId, userId, vehicleId, 60));

        verify(redisTemplate).delete("lock:slot:" + slotId);
        verify(bookingRepo, never()).save(any());
    }

    @Test
    void bookSlot_whenVehicleNotFound_throws() {
        when(vehicleRepo.findById(vehicleId)).thenReturn(Optional.empty());

        RuntimeException ex = assertThrows(RuntimeException.class,
                () -> service.bookSlot(slotId, userId, vehicleId, 60));

        assertEquals("Vehicle not found", ex.getMessage());
    }

    @Test
    void bookSlot_whenVehicleBelongsToAnotherUser_throws() {
        RuntimeException ex = assertThrows(RuntimeException.class,
                () -> service.bookSlot(slotId, UUID.randomUUID(), vehicleId, 60));

        assertEquals("This is not your vehicle", ex.getMessage());
    }

    @Test
    void bookSlot_whenVehicleAlreadyParked_throws() {
        Booking existing = mock(Booking.class);
        Slot otherSlot = mock(Slot.class);
        Floor otherFloor = mock(Floor.class);
        Building otherBuilding = mock(Building.class);
        when(existing.getSlot()).thenReturn(otherSlot);
        when(otherSlot.getFloor()).thenReturn(otherFloor);
        when(otherFloor.getBuilding()).thenReturn(otherBuilding);
        when(otherBuilding.getName()).thenReturn("City Mall");
        when(bookingRepo.findFirstByVehicle_IdAndStatus(vehicleId, "active"))
                .thenReturn(Optional.of(existing));

        RuntimeException ex = assertThrows(RuntimeException.class,
                () -> service.bookSlot(slotId, userId, vehicleId, 60));

        assertTrue(ex.getMessage().contains("already parked at City Mall"));
    }

    @Test
    void bookSlot_whenSlotAlreadyBooked_throws() {
        when(slot.getStatus()).thenReturn("booked");

        RuntimeException ex = assertThrows(RuntimeException.class,
                () -> service.bookSlot(slotId, userId, vehicleId, 60));

        assertEquals("Bay already booked", ex.getMessage());
        verify(bookingRepo, never()).save(any());
    }

    @Test
    void bookSlot_whenVehicleTypeMismatch_throws() {
        when(slot.getVehicleType()).thenReturn("bike");

        RuntimeException ex = assertThrows(RuntimeException.class,
                () -> service.bookSlot(slotId, userId, vehicleId, 60));

        assertTrue(ex.getMessage().contains("This bay is for"));
    }

    @Test
    void bookSlot_alwaysReleasesBothLocks_evenOnFailure() {
        when(slot.getStatus()).thenReturn("booked");

        assertThrows(RuntimeException.class,
                () -> service.bookSlot(slotId, userId, vehicleId, 60));

        verify(redisTemplate).delete("lock:slot:" + slotId);
        verify(redisTemplate).delete("lock:vehicle:" + vehicleId);
    }

    // ---------- endBooking / expire ----------

    @Test
    void endBooking_success_completesBookingAndFreesSlot() {
        UUID bookingId = UUID.randomUUID();
        Booking booking = new Booking();
        booking.setUser(user);
        booking.setSlot(slot);
        booking.setStatus("active");
        when(bookingRepo.findById(bookingId)).thenReturn(Optional.of(booking));

        Booking result = service.endBooking(bookingId, userId);

        assertEquals("completed", result.getStatus());
        verify(slot).setStatus("free");
        verify(slotRepo).save(slot);
    }

    @Test
    void endBooking_whenNotOwner_throws() {
        UUID bookingId = UUID.randomUUID();
        Booking booking = new Booking();
        booking.setUser(user);
        booking.setStatus("active");
        when(bookingRepo.findById(bookingId)).thenReturn(Optional.of(booking));

        RuntimeException ex = assertThrows(RuntimeException.class,
                () -> service.endBooking(bookingId, UUID.randomUUID()));

        assertEquals("Not your booking", ex.getMessage());
    }

    @Test
    void endBooking_whenAlreadyCompleted_throws() {
        UUID bookingId = UUID.randomUUID();
        Booking booking = new Booking();
        booking.setUser(user);
        booking.setStatus("completed");
        when(bookingRepo.findById(bookingId)).thenReturn(Optional.of(booking));

        RuntimeException ex = assertThrows(RuntimeException.class,
                () -> service.endBooking(bookingId, userId));

        assertEquals("Booking already ended", ex.getMessage());
    }

    @Test
    void expireOverdueBookings_completesEachOverdueBooking() {
        Booking b = new Booking();
        b.setSlot(slot);
        b.setStatus("active");
        when(bookingRepo.findByStatusAndEndTimeBefore(eq("active"), any(LocalDateTime.class)))
                .thenReturn(List.of(b));

        service.expireOverdueBookings();

        assertEquals("completed", b.getStatus());
        verify(slot).setStatus("free");
    }
}