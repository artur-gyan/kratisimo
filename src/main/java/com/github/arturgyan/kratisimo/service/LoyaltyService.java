package com.github.arturgyan.kratisimo.service;

import com.github.arturgyan.kratisimo.dto.LoyaltyResponse;
import com.github.arturgyan.kratisimo.entity.Appointment;
import com.github.arturgyan.kratisimo.entity.BusinessSettings;
import com.github.arturgyan.kratisimo.entity.LoyaltyReward;
import com.github.arturgyan.kratisimo.entity.User;
import com.github.arturgyan.kratisimo.enums.AppointmentStatus;
import com.github.arturgyan.kratisimo.repository.AppointmentRepository;
import com.github.arturgyan.kratisimo.repository.AppointmentRepository.StampCountProjection;
import com.github.arturgyan.kratisimo.repository.LoyaltyRewardRepository;
import com.github.arturgyan.kratisimo.repository.LoyaltyRewardRepository.ConsumedStampsProjection;
import com.github.arturgyan.kratisimo.repository.UserRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The SINGLE source of truth for loyalty rewards: a ledger model (D173).
 *
 * STORED (facts: written once, never recalculated):
 *   - stamp      : appointments.loyalty_stamp      -> on "Completed", if the program is active
 *   - reward     : a row in loyalty_rewards        -> with the % and N at that moment
 *   - redemption : appointments.loyalty_reward_id  -> at booking time
 *
 * DERIVED (not stored):
 *   - progress = stamps - sum of the rewards' visits_required
 *   - free     = a reward with no non-cancelled appointment -> cancelling gives it back with ZERO code
 *
 * Every WRITE to a customer's ledger goes through lockLedgerOf (D176).
 * Reads don't lock anything.
 */
@Service
public class LoyaltyService {

    private static final AppointmentStatus CANCELLED = AppointmentStatus.CANCELLED;

    private final AppointmentRepository appointmentRepository;
    private final LoyaltyRewardRepository rewardRepository;
    private final UserRepository userRepository;
    private final SettingsProvider settingsProvider;

    public LoyaltyService(AppointmentRepository appointmentRepository,
                          LoyaltyRewardRepository rewardRepository,
                          UserRepository userRepository,
                          SettingsProvider settingsProvider) {
        this.appointmentRepository = appointmentRepository;
        this.rewardRepository = rewardRepository;
        this.userRepository = userRepository;
        this.settingsProvider = settingsProvider;
    }

    // ═══════════════════════════════ READ ═══════════════════════════════

    /** One customer ("My appointments", the admin's "New appointment"). */
    @Transactional(readOnly = true)
    public LoyaltyResponse getStatus(Long customerId) {
        return getStatuses(List.of(customerId)).get(customerId);
    }

    /**
     * Many customers with a FIXED number of queries (3), no matter how many (D128).
     * Key: customerId. A customer with nothing -> 0 stamps, 0 rewards.
     */
    @Transactional(readOnly = true)
    public Map<Long, LoyaltyResponse> getStatuses(List<Long> customerIds) {
        if (customerIds.isEmpty()) {
            return Map.of();   // guard: don't run IN () with an empty list
        }

        BusinessSettings rule = settingsProvider.get();   // ONCE (D69)

        Map<Long, Long> stamps = stampsOf(customerIds);
        Map<Long, Long> consumed = consumedOf(customerIds);

        // groupingBy keeps the query order -> in each list, the 1st is the oldest.
        // r.getCustomer() is a lazy proxy; getId() does NOT load it (it already knows the id).
        Map<Long, List<LoyaltyReward>> free = rewardRepository
                .findFreeOldestFirst(customerIds, CANCELLED).stream()
                .collect(Collectors.groupingBy(r -> r.getCustomer().getId()));

        return customerIds.stream()
                .distinct()
                .collect(Collectors.toMap(
                        Function.identity(),
                        id -> compute(
                                stamps.getOrDefault(id, 0L),
                                consumed.getOrDefault(id, 0L),
                                free.getOrDefault(id, List.of()),
                                rule)));
    }

    // ═══════════════════════ WRITE 1: "Completed" ═══════════════════════

    /**
     * Called by AdminAppointmentService AFTER setStatus(COMPLETED)
     * (the CHECK in V8 accepts a stamp ONLY on COMPLETED).
     *
     * Walk-in -> nothing (no account = not in the program, D139).
     * Inactive program -> nothing (rule 7). The stamp is NEVER given later:
     * it's a fact of that moment, not something calculated afterwards.
     */
    @Transactional
    public void recordCompletion(Appointment appointment) {
        User customer = appointment.getCustomer();
        if (customer == null) {
            return;
        }

        BusinessSettings rule = settingsProvider.get();
        if (!rule.isLoyaltyEnabled()) {
            return;
        }

        appointment.setLoyaltyStamp(true);
        settle(customer, rule);
    }

    // ═══════════════════════════ WRITE 2: booking ═══════════════════════════

    /**
     * Fills ALL the price fields of the appointment: reward, %, discount amount, final price.
     * ONE place for book() AND adminBook(), so the pricing rule is never duplicated.
     *
     * Precondition: appointment.customer is ALREADY set (null = walk-in).
     *
     * Lock BEFORE asking "which reward is free?": a second booking by the same customer
     * at the same time waits, and after the first one commits it sees the reward as TAKEN
     * -> it gets the next one or 0%. The partial unique index stays as a safety net (D45).
     *
     * The discount applies ONLY to this new appointment; existing bookings don't change (rule 8).
     */
    @Transactional
    public void applyLoyaltyPricing(Appointment appointment, BigDecimal subtotal) {
        LoyaltyReward reward = null;

        User customer = appointment.getCustomer();
        if (customer != null && settingsProvider.get().isLoyaltyEnabled()) {
            rewardRepository.lockLedgerOf(customer.getId());
            reward = rewardRepository
                    .findFreeOldestFirst(List.of(customer.getId()), CANCELLED).stream()
                    .findFirst()
                    .orElse(null);
        }

        // The REWARD's %, not the current rule's (rule 6).
        int percent = (reward != null) ? reward.getDiscountPercent() : 0;
        BigDecimal discountAmount = discountAmount(subtotal, percent);

        appointment.setLoyaltyReward(reward);
        appointment.setDiscountPercent(percent);             // snapshot (D6)
        appointment.setDiscountAmount(discountAmount);
        appointment.setTotalPrice(subtotal.subtract(discountAmount));
        // Invariant: totalPrice + discountAmount = subtotal = sum of priceSnapshot.
    }

    // ═══════════════════ WRITE 3: settings change (D175) ═══════════════════

    /**
     * After saving the settings: anyone who NOW reaches the goal (e.g. N was lowered)
     * gets their rewards IMMEDIATELY, with the rule that was just saved.
     *
     * Called inside SettingsService's transaction: settingsProvider.get()
     * does findById on the same EntityManager -> it returns the SAME managed object
     * (first-level cache), with the NEW values, even before the flush.
     *
     * Two phases:
     *   1) no lock, 2 batch queries -> who MIGHT reach the goal (usually nobody)
     *   2) only for them: settle() = lock + count AGAIN + create
     * The recount under the lock is what matters; phase 1 only avoids
     * locking every customer on every save.
     */
    @Transactional
    public void settleAll() {
        BusinessSettings rule = settingsProvider.get();
        if (!rule.isLoyaltyEnabled()) {
            return;   // inactive: rewards will be created when it's re-enabled (same endpoint)
        }

        Map<Long, Long> stamps = appointmentRepository.countStampsForAllCustomers().stream()
                .collect(Collectors.toMap(
                        StampCountProjection::getCustomerId,
                        StampCountProjection::getStamps));
        if (stamps.isEmpty()) {
            return;
        }

        Map<Long, Long> consumed = consumedOf(new ArrayList<>(stamps.keySet()));
        int n = rule.getLoyaltyVisitsRequired();

        stamps.forEach((customerId, stampCount) -> {
            long progress = stampCount - consumed.getOrDefault(customerId, 0L);
            if (progress >= n) {
                // getReferenceById: a proxy with no SELECT, enough for the reward's FK.
                settle(userRepository.getReferenceById(customerId), rule);
            }
        });
    }

    // ═════════════════════════════ INTERNAL ═════════════════════════════

    /**
     * The ONLY place where rewards are created. Shared by completion and settings (D175).
     *
     * lock -> count -> while progress >= N: new reward with the current rule.
     * The counts run AFTER the lock: if another transaction created a reward for the same
     * customer, we waited for it, and COUNT/SUM (READ COMMITTED) already sees its commit.
     *
     * while, not if: lowering N from 7 to 3 with progress 6 = TWO rewards, progress 0/3
     * (rule 6: stamps are never lost, they just fill smaller cards).
     */
    private void settle(User customer, BusinessSettings rule) {
        Long id = customer.getId();
        rewardRepository.lockLedgerOf(id);

        List<Long> ids = List.of(id);
        long progress = stampsOf(ids).getOrDefault(id, 0L)
                - consumedOf(ids).getOrDefault(id, 0L);

        int n = rule.getLoyaltyVisitsRequired();
        while (progress >= n) {
            rewardRepository.save(LoyaltyReward.earn(customer, rule));
            progress -= n;
        }
    }

    private Map<Long, Long> stampsOf(List<Long> customerIds) {
        return appointmentRepository.countStampsByCustomer(customerIds).stream()
                .collect(Collectors.toMap(
                        StampCountProjection::getCustomerId,
                        StampCountProjection::getStamps));
    }

    private Map<Long, Long> consumedOf(List<Long> customerIds) {
        return rewardRepository.sumConsumedStampsByCustomer(customerIds).stream()
                .collect(Collectors.toMap(
                        ConsumedStampsProjection::getCustomerId,
                        ConsumedStampsProjection::getConsumedStamps));
    }

    /**
     * The display rule: a PURE function (numbers/list in, DTO out).
     */
    private static LoyaltyResponse compute(long stamps, long consumed,
                                           List<LoyaltyReward> freeOldestFirst,
                                           BusinessSettings rule) {
        int n = rule.getLoyaltyVisitsRequired();
        boolean enabled = rule.isLoyaltyEnabled();

        // Active: settle always keeps progress < N.
        // Inactive + lowered N: it can be >= N -> we show a "full card" (N/N);
        // the rewards are created when it's re-enabled (settleAll).
        int progress = (int) Math.min(stamps - consumed, n);

        long available = enabled ? freeOldestFirst.size() : 0;   // rule 7: frozen
        int nextRewardPercent = (available > 0)
                ? freeOldestFirst.get(0).getDiscountPercent()
                : 0;

        return new LoyaltyResponse(
                enabled,
                n,
                rule.getLoyaltyDiscountPercent(),
                stamps,
                progress,
                available,
                nextRewardPercent);
    }

    /**
     * subtotal x percent / 100, with 2 decimals, HALF_UP (D29: BigDecimal, never double).
     * Without scale + RoundingMode, a division with infinite decimals throws ArithmeticException.
     * Now private: only applyLoyaltyPricing does pricing.
     */
    private static BigDecimal discountAmount(BigDecimal subtotal, int percent) {
        return subtotal
                .multiply(BigDecimal.valueOf(percent))
                .divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
    }
}
