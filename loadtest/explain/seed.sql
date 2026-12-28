\timing on
INSERT INTO users (id, email, password_hash, display_name)
  SELECT gen_random_uuid(), 'u'||g||'@seed.local', 'x', 'User '||g FROM generate_series(1,20000) g;
INSERT INTO categories (id, name, slug) SELECT gen_random_uuid(), 'Cat '||g, 'cat-'||g FROM generate_series(1,40) g;
INSERT INTO products (id, name, family_key, brand, brand_key) SELECT gen_random_uuid(), 'Product '||g, 'fam-'||g, 'Brand '||(g%50), 'brand-'||(g%50) FROM generate_series(1,5000) g;
INSERT INTO product_variants (id, product_id, name, variant_key) SELECT gen_random_uuid(), p.id, 'Variant', 'v-'||row_number() over () FROM products p;
INSERT INTO product_listings (id, product_id, variant_id, provider_code, store_host, canonical_url, source_url, extraction_source, extraction_confidence, extracted_at, title, advertised_price, currency)
  SELECT gen_random_uuid(), v.product_id, v.id, 'GENERIC', 'shop.example', 'https://shop.example/'||v.id, 'https://shop.example/'||v.id, 'JSON_LD', 0.9, now(), 'Listing', 1000, 'RWF' FROM product_variants v;
-- 50k groups: ~3% OPEN, 1% TARGET_REACHED, 1% PAYMENT_PENDING, rest finished
INSERT INTO buying_groups (id, title, variant_id, listing_id, organizer_id, status, target_quantity, currency, starts_at, deadline, fulfillment_type, pickup_location, committed_quantity, participant_count, payment_deadline, created_at)
  SELECT gen_random_uuid(), 'Group '||g||' rice sugar oil', l.variant_id, l.id, (SELECT id FROM users ORDER BY id OFFSET (g % 20000) LIMIT 1),
         CASE WHEN g%100<3 THEN 'OPEN' WHEN g%100=3 THEN 'TARGET_REACHED' WHEN g%100=4 THEN 'PAYMENT_PENDING' WHEN g%100<60 THEN 'COMPLETED' WHEN g%100<80 THEN 'FAILED' ELSE 'CANCELLED' END,
         100, 'RWF', now() - interval '60 days', now() + (g%100 - 50) * interval '1 day', 'PICKUP', 'Kigali hub', 40, 10,
         CASE WHEN g%100=4 THEN now() + interval '1 day' END, now() - (g * interval '20 seconds')
  FROM generate_series(1,50000) g JOIN LATERAL (SELECT id, variant_id FROM product_listings OFFSET (g % 5000) LIMIT 1) l ON true;
