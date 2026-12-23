package com.rsargsyan.grabberr.main_ctx.adapters.driving.scheduler;

import com.rsargsyan.grabberr.main_ctx.core.app.TorboxMetadataService;
import org.springframework.stereotype.Component;

@Component
public class TorboxMetadataJob {

  private final TorboxMetadataService torboxMetadataService;

  public TorboxMetadataJob(TorboxMetadataService torboxMetadataService) {
    this.torboxMetadataService = torboxMetadataService;
  }

  public void poll() {
    torboxMetadataService.poll();
  }
}
