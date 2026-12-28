-- 300 products with one variant and one listing each (RWF), so that load-test groups have something to be about. Idempotent by name.
INSERT INTO products (id, name, family_key, brand, brand_key)
  SELECT gen_random_uuid(), 'Load product ' || g, 'load-fam-' || g, 'Brand ' || (g % 20), 'brand-' || (g % 20)
  FROM generate_series(1, 300) g
  WHERE NOT EXISTS (SELECT 1 FROM products WHERE family_key = 'load-fam-' || g);
INSERT INTO product_variants (id, product_id, name, variant_key)
  SELECT gen_random_uuid(), p.id, '25kg bag', 'load-' || p.family_key FROM products p
  WHERE p.family_key LIKE 'load-fam-%' AND NOT EXISTS (SELECT 1 FROM product_variants v WHERE v.product_id = p.id);
INSERT INTO product_listings (id, product_id, variant_id, provider_code, store_host, canonical_url, source_url, title, advertised_price, currency, extraction_source, extraction_confidence, extracted_at)
  SELECT gen_random_uuid(), v.product_id, v.id, 'GENERIC', 'shop.example', 'https://shop.example/load/' || v.id, 'https://shop.example/load/' || v.id, 'Load listing', 25000, 'RWF', 'JSON_LD', 0.9, now()
  FROM product_variants v JOIN products p ON p.id = v.product_id
  WHERE p.family_key LIKE 'load-fam-%' AND NOT EXISTS (SELECT 1 FROM product_listings l WHERE l.variant_id = v.id);
SELECT v.id FROM product_variants v JOIN products p ON p.id = v.product_id WHERE p.family_key LIKE 'load-fam-%' ORDER BY p.family_key;
