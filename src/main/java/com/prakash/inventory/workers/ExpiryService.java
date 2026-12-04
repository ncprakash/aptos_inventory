package com.prakash.inventory.workers;

import com.prakash.inventory.reservation.InventoryRepository;
import com.prakash.inventory.reservation.ReservationRepository;
import com.prakash.inventory.reservation.ReservationRepository.HeldLine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/** Expires one batch of overdue holds, in one transaction. */
@Service
public class ExpiryService {

    private static final Logger log = LoggerFactory.getLogger(ExpiryService.class);

    private final ReservationRepository reservations;
    private final InventoryRepository inventory;

    public ExpiryService(ReservationRepository reservations, InventoryRepository inventory) {
        this.reservations = reservations;
        this.inventory = inventory;
    }

    /**
     * @return how many holds were expired (0 = nothing left to do)
     */
    @Transactional
    public int expireBatch(int batchSize) {
        // 1. Lock overdue ACTIVE holds (skipping any the other replica is handling).
        List<UUID> ids = reservations.lockExpiredActive(batchSize);
        if (ids.isEmpty()) {
            return 0;
        }

        // 2. Give their stock back: one release per (sku, node), in sorted order.
        for (HeldLine line : reservations.sumLines(ids)) {
            inventory.release(line.skuId(), line.nodeId(), line.bucket(), line.qty());
        }

        // 3. Mark them EXPIRED. Commit happens when this method returns:
        //    stock released + status changed together, or neither.
        reservations.changeStatus(ids, "ACTIVE", "EXPIRED");
        log.info("Expired {} hold(s)", ids.size());
        return ids.size();
    }
}
