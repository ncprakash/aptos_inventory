#!/usr/bin/env bash
# Level 2 check: "recovers after kill -9 with no leaked reservations".
#
#   1. reserve 20 units of SKU-SOCK (one per customer)
#   2. start 20 checkouts at the same time through Nginx (half land on app1)
#   3. while payments are in flight, kill -9 app1 (no shutdown hooks, no cleanup)
#   4. wait for app2's recovery worker to finish or undo what app1 left behind
#   5. check the database: no stuck checkouts, no stuck holds, reserved == live holds,
#      units sold == units in shipments
#   6. clients whose request died with app1 retry with the SAME Idempotency-Key
#
# Run from the project folder (Git Bash on Windows works) after:  docker compose up -d --build
set -u
BASE=${BASE:-http://localhost:8080}
N=${N:-20}
SKU=SKU-SOCK
RUN=$RANDOM$RANDOM
sql() { docker compose exec -T postgres psql -U inventory -d inventory -tAc "$1" | tr -d '[:space:]'; }
say() { printf '\n== %s\n' "$*"; }

say "Before: stock of $SKU"
docker compose exec -T postgres psql -U inventory -d inventory -c \
  "SELECT node_id, on_hand, reserved FROM inventory WHERE sku_id='$SKU' ORDER BY node_id"
ON_HAND_BEFORE=$(sql "SELECT sum(on_hand) FROM inventory WHERE sku_id='$SKU'")
SOLD_BEFORE=$(sql "SELECT coalesce(sum(qty),0) FROM shipment_lines WHERE sku_id='$SKU'")

say "1. Reserving $N x 1 $SKU"
RES=()
for i in $(seq 1 "$N"); do
  id=$(curl -s -X POST "$BASE/reservations" -H "Idempotency-Key: k9-res-$RUN-$i" \
        -H 'Content-Type: application/json' \
        -d "{\"shipLat\":28.6,\"shipLon\":77.2,\"lines\":[{\"skuId\":\"$SKU\",\"qty\":1}]}" \
       | sed -n 's/.*"reservationId":"\([^"]*\)".*/\1/p')
  [ -n "$id" ] && RES+=("$id")
done
echo "reserved ${#RES[@]}"

say "2. Starting ${#RES[@]} checkouts in parallel"
OUT=$(mktemp -d)
for i in "${!RES[@]}"; do
  ( curl -s -o /dev/null -w '%{http_code}' --max-time 60 -X POST "$BASE/checkout" \
      -H "Idempotency-Key: k9-co-$RUN-$i" -H 'Content-Type: application/json' \
      -d "{\"reservationId\":\"${RES[$i]}\"}" > "$OUT/$i" ) &
done

sleep 0.3
say "3. kill -9 app1 (payments in flight)"
docker compose kill -s SIGKILL app1
wait
echo "HTTP codes seen by clients:"; cat "$OUT"/* | fold -w3 | sort | uniq -c

say "Right after the crash"
echo "stuck checkouts: $(sql "SELECT count(*) FROM checkouts WHERE status IN ('PAYMENT_PENDING','PAYMENT_UNKNOWN','PAID')")"

say "4. Waiting for app2's recovery worker (grace period is 30s)"
for t in $(seq 1 40); do
  STUCK=$(sql "SELECT count(*) FROM checkouts WHERE status IN ('PAYMENT_PENDING','PAYMENT_UNKNOWN','PAID')")
  HOLDS=$(sql "SELECT count(*) FROM reservations WHERE status='CHECKING_OUT'")
  printf '  %3ss  stuck checkouts=%s  stuck holds=%s\n' $((t*5)) "$STUCK" "$HOLDS"
  [ "$STUCK" = 0 ] && [ "$HOLDS" = 0 ] && break
  sleep 5
done

say "5. Checking invariants"
FAIL=0
check() { if [ "$2" = "$3" ]; then echo "  PASS  $1 ($2)"; else echo "  FAIL  $1: got $2, expected $3"; FAIL=1; fi; }
check "no unfinished checkouts" "$(sql "SELECT count(*) FROM checkouts WHERE status IN ('PAYMENT_PENDING','PAYMENT_UNKNOWN','PAID')")" 0
check "no holds stuck in CHECKING_OUT" "$(sql "SELECT count(*) FROM reservations WHERE status='CHECKING_OUT'")" 0
check "reserved == sum of live holds, every row" "$(sql "
  SELECT count(*) FROM inventory i
   WHERE i.reserved <> coalesce((SELECT sum(l.qty) FROM reservation_lines l
                                   JOIN reservations r ON r.id = l.reservation_id
                                  WHERE r.status IN ('ACTIVE','CHECKING_OUT')
                                    AND l.sku_id = i.sku_id AND l.node_id = i.node_id), 0)")" 0
SOLD=$(( $(sql "SELECT coalesce(sum(qty),0) FROM shipment_lines WHERE sku_id='$SKU'") - SOLD_BEFORE ))
LEFT=$(( ON_HAND_BEFORE - $(sql "SELECT sum(on_hand) FROM inventory WHERE sku_id='$SKU'") ))
check "units that left on_hand == units in shipments" "$LEFT" "$SOLD"
check "every confirmed checkout has exactly one order" "$(sql "
  SELECT count(*) FROM checkouts c WHERE c.status='CONFIRMED'
     AND (SELECT count(*) FROM orders o WHERE o.checkout_id = c.id) <> 1")" 0

say "Outcome of the $N checkouts"
docker compose exec -T postgres psql -U inventory -d inventory -c \
  "SELECT c.status, count(*) FROM checkouts c JOIN reservation_lines l ON l.reservation_id = c.reservation_id
    WHERE l.sku_id='$SKU' AND c.created_at > now() - interval '15 minutes' GROUP BY 1 ORDER BY 1"

say "6. Clients that got an error retry with the SAME key (now answered by app2)"
for i in "${!RES[@]}"; do
  code=$(cat "$OUT/$i")
  case "$code" in 2*|402) ;; *)
    again=$(curl -s -o /dev/null -w '%{http_code}' --max-time 30 -X POST "$BASE/checkout" \
             -H "Idempotency-Key: k9-co-$RUN-$i" -H 'Content-Type: application/json' \
             -d "{\"reservationId\":\"${RES[$i]}\"}")
    echo "  checkout $i: first $code -> retry $again" ;;
  esac
done

say "Bringing app1 back"
docker compose start app1 >/dev/null && echo "app1 restarted"
rm -rf "$OUT"
[ "$FAIL" = 0 ] && echo -e "\nALL CHECKS PASSED: no leaked reservations after kill -9" || { echo -e "\nSOME CHECKS FAILED"; exit 1; }
