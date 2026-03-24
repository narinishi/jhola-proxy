package com.jhola.proxy.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

@JsonIgnoreProperties(ignoreUnknown = true)
public class JholaPortMap {
    @JsonProperty("direct")
    private int direct;

    @JsonProperty("hola")
    private int hola;

    @JsonProperty("peer")
    private int peer;

    @JsonProperty("trial")
    private int trial;

    @JsonProperty("trial_peer")
    private int trialPeer;

    // Getters
    public int getDirect() { return direct; }
    public int getHola() { return hola; }
    public int getPeer() { return peer; }
    public int getTrial() { return trial; }
    public int getTrialPeer() { return trialPeer; }

    // Setters
    public void setDirect(int direct) { this.direct = direct; }
    public void setHola(int hola) { this.hola = hola; }
    public void setPeer(int peer) { this.peer = peer; }
    public void setTrial(int trial) { this.trial = trial; }
    public void setTrialPeer(int trialPeer) { this.trialPeer = trialPeer; }
}