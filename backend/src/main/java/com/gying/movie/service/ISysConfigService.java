package com.gying.movie.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.gying.movie.entity.SysConfig;
import java.util.Map;

public interface ISysConfigService extends IService<SysConfig> {

    /**
     * Get configuration value by key
     * 
     * @param key          Configuration key
     * @param defaultValue Default value if key not found
     * @return Configuration value
     */
    String getConfigValue(String key, String defaultValue);

    /**
     * Update configuration value
     * 
     * @param key   Configuration key
     * @param value New value
     * @return true if update successful
     */
    boolean updateConfig(String key, String value);

    /** Optional bulk cached snapshot of config_key -> config_value; null means fall back to getConfigValue. */
    default Map<String, String> getAllConfigValues() {
        return null;
    }
}
