package com.bulkmate.common.settings;

import com.bulkmate.common.api.ApiException;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Runtime-configurable business rules (fees, policies). Values are validated by type on write. */
@Service
@RequiredArgsConstructor
public class PlatformSettingsService {
    private final PlatformSettingRepository repo;
    private final Clock clock;

    @Transactional(readOnly = true)
    public List<PlatformSetting> all() {
        return repo.findAll().stream().sorted((a, b) -> a.getKey().compareTo(b.getKey())).toList();
    }

    @Transactional(readOnly = true)
    public String get(String key, String fallback) {
        return repo.findById(key).map(PlatformSetting::getValue).orElse(fallback);
    }

    public BigDecimal decimal(String key, String fallback) {
        return new BigDecimal(get(key, fallback));
    }

    public int integer(String key, int fallback) {
        return Integer.parseInt(get(key, String.valueOf(fallback)));
    }

    public boolean bool(String key, boolean fallback) {
        return Boolean.parseBoolean(get(key, String.valueOf(fallback)));
    }

    @Transactional
    public PlatformSetting update(String key, String value, UUID actor) {
        PlatformSetting s = repo.findById(key).orElseThrow(() -> ApiException.notFound("Setting " + key));
        validate(s.getValue(), value);
        s.setValue(value);
        s.setUpdatedBy(actor);
        s.setUpdatedAt(Instant.now(clock));
        return repo.save(s);
    }

    /** New value must parse as the same kind as the old one (decimal / integer / boolean) and be non-negative. */
    private void validate(String old, String neu) {
        try {
            if (old.equals("true") || old.equals("false")) {
                if (!neu.equals("true") && !neu.equals("false")) throw new IllegalArgumentException();
            } else if (old.matches("-?\\d+")) {
                if (Integer.parseInt(neu) < 0) throw new IllegalArgumentException();
            } else if (new BigDecimal(neu).signum() < 0) {
                throw new IllegalArgumentException();
            }
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("INVALID_SETTING", "Value '" + neu + "' is not valid for this setting");
        }
    }
}
