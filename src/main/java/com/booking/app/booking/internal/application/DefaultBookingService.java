package com.booking.app.booking.internal.application;

import com.booking.app.booking.AvailableSlotsResponse;
import com.booking.app.booking.BookingCancelledEvent;
import com.booking.app.booking.BookingConfirmedEvent;
import com.booking.app.booking.BookingNotFoundException;
import com.booking.app.booking.BookingResponse;
import com.booking.app.booking.BookingService;
import com.booking.app.booking.BookingSlotAlreadyTakenException;
import com.booking.app.booking.BookingStatus;
import com.booking.app.booking.ResourceRevenueResponse;
import com.booking.app.booking.RevenueReportResponse;
import com.booking.app.booking.internal.domain.Booking;
import com.booking.app.booking.internal.domain.BookingInterval;
import com.booking.app.booking.internal.domain.BookingPricing;
import com.booking.app.booking.internal.domain.CustomerDetails;
import com.booking.app.booking.internal.infrastructure.BookingMapper;
import com.booking.app.booking.internal.infrastructure.BookingRepository;
import com.booking.app.booking.internal.infrastructure.BookingSpecifications;
import com.booking.app.resource.ResourceResponse;
import com.booking.app.resource.ResourceService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DefaultBookingService implements BookingService {

    private static final Logger log = LoggerFactory.getLogger(DefaultBookingService.class);
    private static final String OVERLAP_BOOKING_CONSTRAINT = "no_overlapping_bookings";
    private static final int MAX_TOP_LIMIT = 100;

    private final BookingRepository bookingRepository;
    private final Clock clock;
    private final ResourceService resourceService;
    private final ApplicationEventPublisher eventPublisher;

    public DefaultBookingService(
            BookingRepository bookingRepository,
            Clock clock,
            ResourceService resourceService,
            ApplicationEventPublisher eventPublisher) {
        this.bookingRepository = bookingRepository;
        this.clock = clock;
        this.resourceService = resourceService;
        this.eventPublisher = eventPublisher;
    }

    private static Instant later(Instant a, Instant b) {
        return a.isAfter(b) ? a : b;
    }

    @Override
    @Transactional
    public BookingResponse create(
            UUID resourceId, String customerEmail, String customerName, Instant startsAt, Instant endsAt) {
        ResourceResponse resourceResponse = resourceService.requireActive(resourceId);
        CustomerDetails details = new CustomerDetails(customerEmail, customerName);
        BookingInterval interval = new BookingInterval(startsAt, endsAt);
        BigDecimal hours = BigDecimal.valueOf(interval.duration().toMinutes())
                .divide(BigDecimal.valueOf(60), 2, RoundingMode.HALF_UP);
        BigDecimal totalAmount = resourceResponse.pricePerHour().multiply(hours).setScale(2, RoundingMode.HALF_UP);
        BookingPricing pricing = new BookingPricing(totalAmount, resourceResponse.currency());
        Booking booking = new Booking(resourceId, details, interval, clock.instant(), pricing);
        persist(booking);
        log.info("Booking created: publicId={}, customerEmail={}", booking.getPublicId(), booking.getCustomerEmail());
        return BookingMapper.toResponse(booking);
    }

    @Override
    @Transactional(readOnly = true)
    public BookingResponse findByPublicId(UUID publicId) {
        return fetchBookingResponse(publicId, null, true);
    }

    @Override
    @Transactional(readOnly = true)
    public BookingResponse findByPublicId(UUID publicId, String callerEmail, boolean isAdmin) {
        return fetchBookingResponse(publicId, callerEmail, isAdmin);
    }

    @Override
    @Transactional(readOnly = true)
    public Page<BookingResponse> findAll(
            UUID resourceId, String customerEmail, BookingStatus status, Instant from, Instant to, Pageable pageable) {
        Specification<Booking> spec = BookingSpecifications.filter(resourceId, customerEmail, status, from, to);
        return bookingRepository.findAll(spec, pageable).map(BookingMapper::toResponse);
    }

    @Override
    @Transactional
    public BookingResponse cancel(UUID publicId, String callerEmail, boolean isAdmin) {
        Booking found = requireBooking(publicId, callerEmail, isAdmin);
        found.cancel(clock.instant());
        persist(found);
        log.info("Booking cancelled: publicId={}", publicId);
        eventPublisher.publishEvent(
                new BookingCancelledEvent(found.getPublicId(), found.getCustomerEmail(), found.getCustomerName()));
        return BookingMapper.toResponse(found);
    }

    @Override
    @Transactional(readOnly = true)
    public AvailableSlotsResponse findAvailableSlots(UUID resourceId, LocalDate date) {
        resourceService.requireActive(resourceId);
        Instant dayStart = date.atStartOfDay(clock.getZone()).toInstant();
        Instant dayEnd = date.plusDays(1).atStartOfDay(clock.getZone()).toInstant();
        Specification<Booking> spec = BookingSpecifications.activeBookingsInInterval(resourceId, dayStart, dayEnd);
        List<Booking> bookings = bookingRepository.findAll(spec, Sort.by(Sort.Direction.ASC, "startsAt"));
        List<AvailableSlotsResponse.TimeSlot> slots = availableSlots(bookings, dayStart, dayEnd);
        return new AvailableSlotsResponse(resourceId, date, slots);
    }

    @Override
    @Transactional
    public BookingResponse confirm(UUID publicId) {
        Booking found = requireBooking(publicId, null, true);
        found.confirm();
        persist(found);
        log.info("Booking confirmed: publicId={}", publicId);
        eventPublisher.publishEvent(
                new BookingConfirmedEvent(found.getPublicId(), found.getCustomerEmail(), found.getCustomerName()));
        return BookingMapper.toResponse(found);
    }

    private BookingResponse fetchBookingResponse(UUID publicId, String callerEmail, boolean isAdmin) {
        log.debug("Fetching booking by publicId={}", publicId);
        return BookingMapper.toResponse(requireBooking(publicId, callerEmail, isAdmin));
    }

    private List<AvailableSlotsResponse.TimeSlot> availableSlots(
            List<Booking> bookings, Instant dayStart, Instant dayEnd) {
        Instant now = clock.instant();
        Instant windowStart = later(dayStart, now);
        if (windowStart.isAfter(dayEnd)) {
            return new ArrayList<>();
        }
        Instant cursor = windowStart;
        List<AvailableSlotsResponse.TimeSlot> slots = new ArrayList<>();
        for (Booking booking : bookings) {
            if (booking.getStartsAt().isAfter(cursor)) {
                slots.add(new AvailableSlotsResponse.TimeSlot(cursor, booking.getStartsAt()));
            }
            cursor = later(cursor, booking.getEndsAt());
        }
        if (cursor.isBefore(dayEnd)) {
            slots.add(new AvailableSlotsResponse.TimeSlot(cursor, dayEnd));
        }
        return slots;
    }

    private Booking requireBooking(UUID publicId, String callerEmail, boolean isAdmin) {
        if (isAdmin) {
            return bookingRepository.findByPublicId(publicId).orElseThrow(() -> new BookingNotFoundException(publicId));
        }
        return bookingRepository
                .findByPublicIdAndCustomerEmail(publicId, callerEmail)
                .orElseThrow(() -> new BookingNotFoundException(publicId));
    }

    private void persist(Booking booking) {
        try {
            bookingRepository.saveAndFlush(booking);
        } catch (DataIntegrityViolationException e) {
            if (isOverlappingBookingViolation(e)) {
                throw new BookingSlotAlreadyTakenException(booking.getStartsAt(), booking.getEndsAt(), e);
            }
            throw e;
        }
    }

    private boolean isOverlappingBookingViolation(DataIntegrityViolationException e) {
        String message = e.getMostSpecificCause().getMessage();
        return message != null && message.contains(OVERLAP_BOOKING_CONSTRAINT);
    }

    @Override
    @Transactional(readOnly = true)
    public byte[] exportBookingsToExcel(Instant from, Instant to, BookingStatus status) {
        log.info("Generating Excel bookings report: from={}, to={}, status={}", from, to, status);
        Specification<Booking> spec = BookingSpecifications.filter(null, null, status, from, to);
        List<Booking> bookings = bookingRepository.findAll(spec, Sort.by(Sort.Direction.DESC, "startsAt"));
        return BookingExcelExporter.exportToExcel(bookings);
    }

    @Override
    @Transactional(readOnly = true)
    public RevenueReportResponse getRevenueReport(Instant from, Instant to, BookingStatus status) {
        if (from.isAfter(to)) {
            throw new IllegalArgumentException("'from' must not be after 'to'");
        }
        BigDecimal total = bookingRepository.calculateTotalRevenue(status, from, to);
        List<ResourceRevenueResponse> perResource =
                bookingRepository.summarizeRevenueByResource(status, from, to).stream()
                        .map(row ->
                                new ResourceRevenueResponse(row.resourceId(), row.totalBookings(), row.totalRevenue()))
                        .toList();
        return new RevenueReportResponse(from, to, status, total, perResource);
    }

    @Override
    @Transactional(readOnly = true)
    public List<ResourceRevenueResponse> getTopResourcesByRevenue(BookingStatus status, int limit) {
        if (limit < 1 || limit > MAX_TOP_LIMIT) {
            throw new IllegalArgumentException("limit must be between 1 and " + MAX_TOP_LIMIT);
        }
        return bookingRepository.findTopResourcesByRevenue(status.name(), limit).stream()
                .map(row -> new ResourceRevenueResponse(
                        UUID.fromString(row.getResourceId()), row.getTotalBookings(), row.getTotalRevenue()))
                .toList();
    }
}
