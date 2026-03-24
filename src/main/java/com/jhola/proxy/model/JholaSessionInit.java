package com.jhola.proxy.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

@JsonIgnoreProperties(ignoreUnknown = true)
public class JholaSessionInit {
    @JsonProperty("ver")
    private String ver;

    @JsonProperty("key")
    private long key;

    @JsonProperty("country")
    private String country;

    @JsonProperty("blocked")
    private boolean blocked;

    @JsonProperty("permanent")
    private boolean permanent;

    // Getters
    public String getVer() { return ver; }
    public long getKey() { return key; }
    public String getCountry() { return country; }
    public boolean isBlocked() { return blocked; }
    public boolean isPermanent() { return permanent; }

    // Setters (for Jackson deserialization)
    public void setVer(String ver) { this.ver = ver; }
    public void setKey(long key) { this.key = key; }
    public void setCountry(String country) { this.country = country; }
    public void setBlocked(boolean blocked) { this.blocked = blocked; }
    public void setPermanent(boolean permanent) { this.permanent = permanent; }
}