package com.jhola.proxy.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Map;

@JsonIgnoreProperties(ignoreUnknown = true)
public class JholaTunnelInfo {
    @JsonProperty("agent_key")
    private String agentKey;

    @JsonProperty("agent_types")
    private Map<String, String> agentTypes;

    @JsonProperty("ip_list")
    private Map<String, String> ipList;

    @JsonProperty("port")
    private JholaPortMap port;

    @JsonProperty("protocol")
    private Map<String, String> protocol;

    @JsonProperty("vendor")
    private Map<String, String> vendor;

    @JsonProperty("ztun")
    private Map<String, List<String>> ztun;

    // Getters
    public String getAgentKey() { return agentKey; }
    public Map<String, String> getAgentTypes() { return agentTypes; }
    public Map<String, String> getIpList() { return ipList; }
    public JholaPortMap getPort() { return port; }
    public Map<String, String> getProtocol() { return protocol; }
    public Map<String, String> getVendor() { return vendor; }
    public Map<String, List<String>> getZtun() { return ztun; }

    // Setters
    public void setAgentKey(String agentKey) { this.agentKey = agentKey; }
    public void setAgentTypes(Map<String, String> agentTypes) { this.agentTypes = agentTypes; }
    public void setIpList(Map<String, String> ipList) { this.ipList = ipList; }
    public void setPort(JholaPortMap port) { this.port = port; }
    public void setProtocol(Map<String, String> protocol) { this.protocol = protocol; }
    public void setVendor(Map<String, String> vendor) { this.vendor = vendor; }
    public void setZtun(Map<String, List<String>> ztun) { this.ztun = ztun; }
}