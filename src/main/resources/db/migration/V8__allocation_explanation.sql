-- V8: Level 3 "why this node". The allocator's reasons, saved at reserve time from the SAME
-- stock snapshot it decided on (explaining later would use different stock).
ALTER TABLE reservations ADD COLUMN explanation JSON; -- JSON (not JSONB) keeps the field order as written, easier to read
