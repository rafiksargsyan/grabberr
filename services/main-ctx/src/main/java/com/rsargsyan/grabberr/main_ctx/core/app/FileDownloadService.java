package com.rsargsyan.grabberr.main_ctx.core.app;

import com.rsargsyan.grabberr.main_ctx.core.Util;
import com.rsargsyan.grabberr.main_ctx.core.domain.service.TSIDValidator;
import com.rsargsyan.grabberr.main_ctx.core.app.dto.FileDownloadDTO;
import com.rsargsyan.grabberr.main_ctx.core.domain.aggregate.CachedFile;
import com.rsargsyan.grabberr.main_ctx.core.domain.aggregate.Torrent;
import com.rsargsyan.grabberr.main_ctx.core.domain.valueobject.TorrentFile;
import com.rsargsyan.grabberr.main_ctx.core.domain.aggregate.TorrentDownload;
import com.rsargsyan.grabberr.main_ctx.core.domain.valueobject.FileDownloadStatus;
import com.rsargsyan.grabberr.main_ctx.core.domain.valueobject.TorrentStatus;
import com.rsargsyan.grabberr.main_ctx.core.exception.InvalidFileIndexException;
import com.rsargsyan.grabberr.main_ctx.core.exception.ResourceNotFoundException;
import com.rsargsyan.grabberr.main_ctx.core.exception.TorrentNotReadyException;
import com.rsargsyan.grabberr.main_ctx.core.ports.client.FileTransferClient;
import com.rsargsyan.grabberr.main_ctx.core.ports.client.ObjectStorageClient;
import com.rsargsyan.grabberr.main_ctx.core.ports.client.TorrentClient;
import com.rsargsyan.grabberr.main_ctx.core.domain.aggregate.Account;
import com.rsargsyan.grabberr.main_ctx.core.domain.aggregate.CachedFileClaim;
import com.rsargsyan.grabberr.main_ctx.core.ports.repository.AccountRepository;
import com.rsargsyan.grabberr.main_ctx.core.ports.repository.CachedFileClaimRepository;
import com.rsargsyan.grabberr.main_ctx.core.ports.repository.CachedFileRepository;
import com.rsargsyan.grabberr.main_ctx.core.ports.repository.TorrentDownloadRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

@Slf4j
@Service
public class FileDownloadService {

  private static final List<FileDownloadStatus> ACTIVE_STATUSES = List.of(
      FileDownloadStatus.SUBMITTED, FileDownloadStatus.DOWNLOADING,
      FileDownloadStatus.DOWNLOADED, FileDownloadStatus.TRANSFERRING);

  @Value("${grabberr.download-timeout:PT24H}")
  private Duration downloadTimeout;

  @Value("${grabberr.fetching-metadata-timeout:PT5M}")
  private Duration fetchingMetadataTimeout;

  @Value("${grabberr.transfer-min-speed-bps:1048576}")
  private long transferMinSpeedBps;

  // Floor for the size-based transfer timeout: small files would otherwise get ~0s.
  @Value("${grabberr.transfer-min-timeout:PT10M}")
  private Duration transferMinTimeout;

  @Value("${grabberr.transfer-backoff-initial-delay:PT1M}")
  private Duration transferBackoffInitialDelay;

  @Value("${grabberr.transfer-backoff-max-delay:PT30M}")
  private Duration transferBackoffMaxDelay;

  @Value("${grabberr.min-free-space-bytes:10737418240}")
  private long minFreeSpaceBytes;

  @Value("${grabberr.downloads-base-url}")
  private String downloadsBaseUrl;

  @Value("${grabberr.downloaded-file-ttl:PT1H}")
  private Duration downloadedFileTtl;

  @Value("${grabberr.cache-ttl:P15D}")
  private Duration cacheTtl;

  private final TorrentDownloadRepository torrentDownloadRepository;
  private final CachedFileRepository cachedFileRepository;
  private final CachedFileClaimRepository cachedFileClaimRepository;
  private final AccountRepository accountRepository;
  private final TorrentClient torrentClient;
  private final FileTransferClient fileTransferClient;
  private final ObjectStorageClient objectStorageClient;
  private final ApplicationEventPublisher eventPublisher;

  @Lazy
  @Autowired
  private FileDownloadService self;

  @Autowired
  public FileDownloadService(TorrentDownloadRepository torrentDownloadRepository,
                             CachedFileRepository cachedFileRepository,
                             CachedFileClaimRepository cachedFileClaimRepository,
                             AccountRepository accountRepository,
                             TorrentClient torrentClient,
                             FileTransferClient fileTransferClient,
                             ObjectStorageClient objectStorageClient,
                             ApplicationEventPublisher eventPublisher) {
    this.torrentDownloadRepository = torrentDownloadRepository;
    this.cachedFileRepository = cachedFileRepository;
    this.cachedFileClaimRepository = cachedFileClaimRepository;
    this.accountRepository = accountRepository;
    this.torrentClient = torrentClient;
    this.fileTransferClient = fileTransferClient;
    this.objectStorageClient = objectStorageClient;
    this.eventPublisher = eventPublisher;
  }

  @Transactional
  public FileDownloadDTO claim(String torrentDownloadIdStr, int fileIndex, String accountIdStr) {
    return claim(torrentDownloadIdStr, fileIndex, accountIdStr, false);
  }

  /**
   * Claims a file for download. With {@code cache}, the claim also asks for the file to be cached
   * (transferred to S3) as soon as it is downloaded - no need to call /cache inside the short
   * DOWNLOADED window.
   */
  @Transactional
  public FileDownloadDTO claim(String torrentDownloadIdStr, int fileIndex, String accountIdStr, boolean cache) {
    TorrentDownload torrentDownload = findTorrentDownload(torrentDownloadIdStr, accountIdStr);

    if (torrentDownload.getTorrent().getStatus() != TorrentStatus.READY) {
      throw new TorrentNotReadyException();
    }

    boolean validIndex = torrentDownload.getTorrent().getFiles().stream()
        .anyMatch(f -> f.index() == fileIndex);
    if (!validIndex) {
      throw new InvalidFileIndexException();
    }

    Account account = accountRepository.findById(TSIDValidator.validate(accountIdStr))
        .orElseThrow(ResourceNotFoundException::new);

    CachedFile cachedFile = cachedFileRepository
        .findByTorrentIdAndFileIndex(torrentDownload.getTorrent().getId(), fileIndex)
        .orElseGet(() -> {
          CachedFile cf = new CachedFile(torrentDownload.getTorrent(), fileIndex);
          cachedFileRepository.save(cf);
          eventPublisher.publishEvent(new CachedFileSubmittedEvent(cf.getId()));
          return cf;
        });

    expireIfS3Missing(cachedFile);
    if ((cachedFile.getStatus() == FileDownloadStatus.DONE && !cachedFile.isStoredInS3())
        || cachedFile.getStatus() == FileDownloadStatus.FAILED) {
      cachedFile.resetForReclaim();
      cachedFileRepository.save(cachedFile);
      eventPublisher.publishEvent(new CachedFileSubmittedEvent(cachedFile.getId()));
    }

    CachedFileClaim claim = cachedFileClaimRepository.findByCachedFile_IdAndAccount_Id(cachedFile.getId(), account.getId())
        .orElseGet(() -> cachedFileClaimRepository.save(new CachedFileClaim(account, cachedFile)));

    if (cache) {
      claim.requestCache();
      cachedFileClaimRepository.save(claim);
      // Already downloaded: start the transfer now instead of waiting for the next poll.
      if (cachedFile.getStatus() == FileDownloadStatus.DOWNLOADED) {
        startTransfer(cachedFile);
        cachedFileRepository.save(cachedFile);
      }
    }

    return toDTO(cachedFile, claim.isCacheRequested());
  }

  @Transactional
  public void unclaim(String torrentDownloadIdStr, int fileIndex, String accountIdStr) {
    TorrentDownload torrentDownload = findTorrentDownload(torrentDownloadIdStr, accountIdStr);
    Long accountId = TSIDValidator.validate(accountIdStr);

    cachedFileRepository
        .findByTorrentIdAndFileIndex(torrentDownload.getTorrent().getId(), fileIndex)
        .ifPresent(cf -> {
          cachedFileClaimRepository.findByCachedFile_IdAndAccount_Id(cf.getId(), accountId)
              .ifPresent(cachedFileClaimRepository::delete);
          cancelIfNoClaims(cf);
        });
  }

  /**
   * Asks for the file to be cached, in any state: before/while downloading the request is recorded
   * on the account's claim and the transfer starts once the download completes; when DOWNLOADED it
   * starts now; a file that is no longer available (DONE without S3, FAILED) is downloaded again
   * and then cached; TRANSFERRING / cached files are left as they are.
   */
  @Transactional
  public FileDownloadDTO cacheFile(String torrentDownloadIdStr, int fileIndex, String accountIdStr) {
    return claim(torrentDownloadIdStr, fileIndex, accountIdStr, true);
  }

  /** Starts the S3 transfer of a DOWNLOADED file. Returns false if it couldn't start (retried later). */
  private boolean startTransfer(CachedFile cf) {
    try {
      String s3Key = cf.getTorrent().getInfoHash() + "/" + cf.getFileIndex() + extension(cf.getPath());
      fileTransferClient.startTransfer(cf.getPath(), s3Key);
      cf.markTransferring(cf.getPath(), s3Key);
      return true;
    } catch (Exception e) {
      log.warn("startTransfer [{}]: failed, will retry", cf.getPath(), e);
      return false;
    }
  }

  /** Right after a download completes: start caching if any claim asked for it. */
  private void startTransferIfRequested(CachedFile cf) {
    if (cf.getStatus() == FileDownloadStatus.DOWNLOADED
        && cachedFileClaimRepository.existsByCachedFile_IdAndCacheRequestedTrue(cf.getId())) {
      log.info("CachedFile [{}] downloaded and caching was requested, starting transfer", cf.getId());
      startTransfer(cf);
    }
  }

  @Transactional
  public List<FileDownloadDTO> list(String torrentDownloadIdStr, String accountIdStr) {
    TorrentDownload torrentDownload = findTorrentDownload(torrentDownloadIdStr, accountIdStr);
    List<CachedFile> files = cachedFileRepository.findByTorrentId(torrentDownload.getTorrent().getId());
    files.forEach(this::expireIfS3Missing);
    Long accountId = TSIDValidator.validate(accountIdStr);
    return files.stream().map(cf -> toDTO(cf, isCacheRequested(cf, accountId))).toList();
  }

  @Transactional
  public FileDownloadDTO getStatus(String torrentDownloadIdStr, int fileIndex, String accountIdStr) {
    TorrentDownload torrentDownload = findTorrentDownload(torrentDownloadIdStr, accountIdStr);
    Long accountId = TSIDValidator.validate(accountIdStr);
    CachedFile cf = cachedFileRepository
        .findByTorrentIdAndFileIndex(torrentDownload.getTorrent().getId(), fileIndex)
        .filter(c -> cachedFileClaimRepository.findByCachedFile_IdAndAccount_Id(c.getId(), accountId).isPresent())
        .orElseThrow(ResourceNotFoundException::new);
    expireIfS3Missing(cf);
    return toDTO(cf, isCacheRequested(cf, accountId));
  }

  @Transactional
  public void deleteAllForTorrent(Long torrentId) {
    cachedFileClaimRepository.deleteByCachedFile_TorrentId(torrentId);
    cachedFileRepository.findByTorrentId(torrentId).forEach(cf -> {
      if (cf.isStoredInS3()) {
        try {
          objectStorageClient.delete(s3Key(cf));
        } catch (Exception e) {
          log.warn("Failed to delete S3 object [{}] for cachedFile=[{}]", s3Key(cf), cf.getId(), e);
        }
      }
    });
    cachedFileRepository.deleteAllByTorrentId(torrentId);
  }

  @Transactional
  public void cancelClaimsForAccount(Long torrentId, Long accountId) {
    cachedFileClaimRepository.deleteByAccount_IdAndCachedFile_TorrentId(accountId, torrentId);
    cachedFileRepository.findByTorrentId(torrentId).forEach(this::cancelIfNoClaims);
  }

  private void cancelIfNoClaims(CachedFile cf) {
    if (cf.getStatus() == FileDownloadStatus.DONE) {
      if (cf.isStoredInS3() && !cachedFileClaimRepository.existsByCachedFile_Id(cf.getId())) {
        log.info("CachedFile [{}] has no remaining claims, expiring S3 object early", cf.getId());
        expireS3Storage(cf);
      }
      return;
    }
    if (!cachedFileClaimRepository.existsByCachedFile_Id(cf.getId())) {
      if (cf.getStatus() == FileDownloadStatus.TRANSFERRING) {
        log.info("CachedFile [{}] has no remaining claims, cancelling transfer", cf.getId());
        fileTransferClient.cancelTransfer(cf.getPath());
      } else {
        log.info("CachedFile [{}] has no remaining claims, deleting", cf.getId());
      }
      cachedFileRepository.delete(cf);
      boolean anyActive = cachedFileRepository.existsByTorrentIdAndStatusIn(cf.getTorrent().getId(), ACTIVE_STATUSES);
      if (!anyActive) {
        torrentClient.removeTorrent(cf.getTorrent().getEffectiveHash(), true);
      }
    }
  }

  @Transactional
  public void extendCacheLifetime(String torrentDownloadIdStr, int fileIndex, String accountIdStr, int days) {
    TorrentDownload torrentDownload = findTorrentDownload(torrentDownloadIdStr, accountIdStr);
    CachedFile cf = cachedFileRepository
        .findByTorrentIdAndFileIndex(torrentDownload.getTorrent().getId(), fileIndex)
        .orElseThrow(ResourceNotFoundException::new);
    if (cf.getStatus() != FileDownloadStatus.DONE || !cf.isStoredInS3()) return;
    Instant currentExpiry = cf.getS3ExpiresAt() != null ? cf.getS3ExpiresAt() : Instant.now();
    cf.extendS3Expiry(currentExpiry.plus(Duration.ofDays(days)));
    cachedFileRepository.save(cf);
  }

  public void pollExpiredCachedFiles() {
    for (Long id : cachedFileRepository.findExpiredS3FileIds(Instant.now())) {
      String strId = Util.tsidToString(id);
      try {
        self.expireCachedFile(strId);
      } catch (Exception e) {
        log.error("Failed to expire cached file [{}]", strId, e);
      }
    }
  }

  @Transactional
  public void expireCachedFile(String cachedFileIdStr) {
    Long cachedFileId = TSIDValidator.validate(cachedFileIdStr);
    CachedFile cf = cachedFileRepository.findById(cachedFileId).orElse(null);
    if (cf == null || cf.getStatus() != FileDownloadStatus.DONE || !cf.isStoredInS3()) return;
    expireS3Storage(cf);
  }

  private void expireS3Storage(CachedFile cf) {
    try {
      objectStorageClient.delete(s3Key(cf));
    } catch (Exception e) {
      log.warn("Failed to delete S3 object [{}] for cachedFile=[{}]", s3Key(cf), cf.getId(), e);
      return;
    }
    cf.expireS3();
    cachedFileRepository.save(cf);
    log.info("Expired S3 object for cachedFile=[{}] s3Key=[{}]", cf.getId(), s3Key(cf));
  }

  public void pollFileDownloads() {
    pollExpiredCachedFiles();
    for (Long id : cachedFileRepository.findIdsByStatus(FileDownloadStatus.SUBMITTED)) {
      String strId = Util.tsidToString(id);
      try {
        self.processFileDownload(strId);
      } catch (org.springframework.orm.ObjectOptimisticLockingFailureException e) {
        log.debug("Optimistic lock conflict on cached file [{}], will retry next cycle", strId);
      } catch (Exception e) {
        log.error("Failed to process submitted cached file [{}]", strId, e);
      }
    }
    for (Long id : cachedFileRepository.findIdsByStatus(FileDownloadStatus.DOWNLOADING)) {
      String strId = Util.tsidToString(id);
      try {
        self.processCachedFileDownload(strId);
      } catch (Exception e) {
        log.error("Failed to process cached file download [{}]", strId, e);
      }
    }
    for (Long id : cachedFileRepository.findIdsByStatus(FileDownloadStatus.DOWNLOADED)) {
      String strId = Util.tsidToString(id);
      try {
        self.pollDownloadedFile(strId);
      } catch (Exception e) {
        log.error("Failed to poll downloaded file [{}]", strId, e);
      }
    }
    for (Long id : cachedFileRepository.findIdsByStatus(FileDownloadStatus.TRANSFERRING)) {
      String strId = Util.tsidToString(id);
      try {
        self.pollTransferringFile(strId);
      } catch (Exception e) {
        log.error("Failed to poll transferring file [{}]", strId, e);
      }
    }
  }

  @Transactional
  public void processFileDownload(String cachedFileIdStr) {
    Long cachedFileId = TSIDValidator.validate(cachedFileIdStr);
    CachedFile cf = cachedFileRepository.findById(cachedFileId).orElse(null);
    if (cf == null || cf.getStatus() != FileDownloadStatus.SUBMITTED) return;
    cf.recordPoll();
    Instant submittedAt = cf.getSubmittedAt() != null ? cf.getSubmittedAt() : cf.getCreatedAt();
    if (submittedAt.plus(downloadTimeout).isBefore(Instant.now())) {
      cf.markFailed();
      cachedFileRepository.save(cf);
      return;
    }
    Torrent torrent = cf.getTorrent();
    if (torrent.getStatus() != TorrentStatus.READY) {
      cachedFileRepository.save(cf);
      return;
    }
    if (torrentClient.getFiles(torrent.getEffectiveHash()).isEmpty()) {
      java.util.Optional<String> qbtState = torrentClient.getTorrentState(torrent.getEffectiveHash());
      if ("metaDL".equals(qbtState.orElse(null))) {
        java.util.Optional<Instant> addedOn = torrentClient.getTorrentAddedOn(torrent.getEffectiveHash());
        if (addedOn.isPresent() && addedOn.get().plus(fetchingMetadataTimeout).isBefore(Instant.now())) {
          log.warn("Torrent [{}] stuck in metaDL beyond timeout, marking cachedFile [{}] as failed", torrent.getInfoHash(), cf.getId());
          cf.markFailed();
          cachedFileRepository.save(cf);
          return;
        }
        log.warn("Torrent [{}] in metaDL state, waiting for metadata", torrent.getInfoHash());
        cachedFileRepository.save(cf);
        return;
      }
      log.warn("Torrent [{}] missing from qBittorrent — re-adding", torrent.getInfoHash());
      if (torrent.getTorrentS3Key() != null) {
        try {
          torrentClient.addTorrent(torrent.getInfoHash(), objectStorageClient.download(torrent.getTorrentS3Key()));
        } catch (software.amazon.awssdk.services.s3.model.NoSuchKeyException e) {
          log.warn("Torrent [{}] .torrent file missing from S3, clearing s3Key and falling back to downloadUrl", torrent.getInfoHash());
          torrent.setTorrentS3Key(null);
          if (torrent.getDownloadUrl() != null) {
            torrentClient.addTorrent(torrent.getInfoHash(), torrent.getDownloadUrl());
          }
        }
      } else if (torrent.getDownloadUrl() != null) {
        torrentClient.addTorrent(torrent.getInfoHash(), torrent.getDownloadUrl());
      }
      try {
        List<Integer> allIndices = torrent.getFiles().stream().map(TorrentFile::index).toList();
        torrentClient.disableAllFiles(torrent.getEffectiveHash(), allIndices);
      } catch (org.springframework.web.client.HttpClientErrorException.Conflict e) {
        log.warn("Torrent [{}] metadata not yet ready after re-add, will retry next cycle", torrent.getInfoHash());
        cachedFileRepository.save(cf);
        return;
      }
    } else {
      java.util.Optional<String> state = torrentClient.getTorrentState(torrent.getEffectiveHash());
      if (state.map(s -> s.startsWith("stopped") || s.startsWith("paused")).orElse(false)) {
        log.info("Torrent [{}] is in stopped state — disabling all files before enabling target", torrent.getInfoHash());
        List<Integer> allIndices = torrent.getFiles().stream().map(TorrentFile::index).toList();
        torrentClient.disableAllFiles(torrent.getEffectiveHash(), allIndices);
      }
    }
    long fileSize = torrent.getFiles().stream()
        .filter(f -> f.index() == cf.getFileIndex())
        .mapToLong(com.rsargsyan.grabberr.main_ctx.core.domain.valueobject.TorrentFile::sizeBytes)
        .findFirst().orElse(0L);
    long freeSpace = torrentClient.getFreeSpaceBytes();
    if (freeSpace - fileSize < minFreeSpaceBytes) {
      log.warn("Not enough disk space to enable file for cachedFile=[{}]: freeSpace={} fileSize={} minFree={}",
          cf.getId(), freeSpace, fileSize, minFreeSpaceBytes);
      cachedFileRepository.save(cf);
      return;
    }
    torrentClient.enableFile(torrent.getEffectiveHash(), cf.getFileIndex());
    cf.markDownloading();
    cachedFileRepository.save(cf);
  }

  @Transactional
  public void pollTransferringFile(String cachedFileIdStr) {
    Long cachedFileId = TSIDValidator.validate(cachedFileIdStr);
    CachedFile cf = cachedFileRepository.findById(cachedFileId).orElse(null);
    if (cf == null || cf.getStatus() != FileDownloadStatus.TRANSFERRING) return;
    cf.recordPoll();

    long fileSizeBytes = cf.getTorrent().getFiles().stream()
        .filter(f -> f.index() == cf.getFileIndex())
        .mapToLong(TorrentFile::sizeBytes)
        .findFirst().orElse(0L);

    Duration transferTimeout = fileSizeBytes > 0
        ? max(Duration.ofSeconds(fileSizeBytes / transferMinSpeedBps), transferMinTimeout)
        : downloadTimeout;

    Instant startedAt = cf.getTransferringStartedAt() != null ? cf.getTransferringStartedAt() : cf.getCreatedAt();
    if (startedAt.plus(transferTimeout).isBefore(Instant.now())) {
      log.warn("Transfer timeout for cachedFile=[{}] after {}s, marking FAILED", cf.getId(), transferTimeout.toSeconds());
      cf.markFailed();
      cachedFileRepository.save(cf);
      boolean anyActive = cachedFileRepository.existsByTorrentIdAndStatusIn(cf.getTorrent().getId(), ACTIVE_STATUSES);
      if (!anyActive) {
        torrentClient.removeTorrent(cf.getTorrent().getEffectiveHash(), true);
      }
      return;
    }

    FileTransferClient.TransferStatusResult result = fileTransferClient.getTransferStatus(cf.getPath());
    if (result.status() == FileTransferClient.TransferStatus.DONE) {
      cf.markDone(cf.getPath(), fileSizeBytes, Instant.now().plus(cacheTtl));
    } else if (result.status() == FileTransferClient.TransferStatus.RUNNING) {
      if (result.progress() != null) {
        cf.updateProgress(result.progress());
      }
    } else if (result.status() == FileTransferClient.TransferStatus.SOURCE_NOT_FOUND) {
      if (fileSizeBytes > 0 && objectStorageClient.getSize(cf.getS3Key()).filter(s -> s == fileSizeBytes).isPresent()) {
        log.info("Local file of cachedFile=[{}] is gone but it is fully uploaded, marking done", cf.getId());
        cf.markDone(cf.getPath(), fileSizeBytes, Instant.now().plus(cacheTtl));
      } else {
        redownload(cf);
        return;
      }
    } else if (result.status() == FileTransferClient.TransferStatus.FAILED
        || result.status() == FileTransferClient.TransferStatus.CANCELLED
        || result.status() == FileTransferClient.TransferStatus.UNKNOWN) {
      long backoffSeconds = Math.min(
          transferBackoffInitialDelay.toSeconds() * (1L << cf.getTransferRetryCount()),
          transferBackoffMaxDelay.toSeconds());
      if (startedAt.plusSeconds(backoffSeconds).isBefore(Instant.now())) {
        log.info("Retrying transfer for cachedFile=[{}] (attempt {})", cf.getId(), cf.getTransferRetryCount() + 1);
        try {
          fileTransferClient.startTransfer(cf.getPath(), cf.getS3Key());
          cf.retryTransfer();
        } catch (Exception e) {
          log.warn("startTransfer retry [{}]: failed", cf.getPath(), e);
        }
      }
    }

    cachedFileRepository.save(cf);
    if (cf.getStatus() != FileDownloadStatus.TRANSFERRING) {
      boolean anyActive = cachedFileRepository.existsByTorrentIdAndStatusIn(cf.getTorrent().getId(), ACTIVE_STATUSES);
      if (!anyActive) {
        torrentClient.removeTorrent(cf.getTorrent().getEffectiveHash(), true);
      }
    }
  }

  /**
   * The local file disappeared before it was uploaded: back to SUBMITTED, the next poll downloads it
   * again. Claims (and their cache requests) are kept, so it is transferred again once downloaded.
   */
  private void redownload(CachedFile cf) {
    log.warn("Local file [{}] of cachedFile=[{}] not found, downloading it again", cf.getPath(), cf.getId());
    cf.resetForRedownload();
    // Flush first: on a version conflict nothing must have been done in qBittorrent yet.
    cachedFileRepository.saveAndFlush(cf);

    // qBittorrent may still consider the file complete, in which case it wouldn't download it again.
    String infoHash = cf.getTorrent().getEffectiveHash();
    if (torrentClient.getTorrentState(infoHash).isEmpty()) return; // re-added by the next poll
    boolean othersActive = cachedFileRepository.findByTorrentId(cf.getTorrent().getId()).stream()
        .anyMatch(other -> !other.getId().equals(cf.getId()) && ACTIVE_STATUSES.contains(other.getStatus()));
    if (othersActive) {
      torrentClient.recheckTorrent(infoHash); // keeps the other files
    } else {
      torrentClient.removeTorrent(infoHash, true);
    }
  }

  @Transactional
  public void processCachedFileDownload(String cachedFileIdStr) {
    Long cachedFileId = TSIDValidator.validate(cachedFileIdStr);
    CachedFile cf = cachedFileRepository.findById(cachedFileId).orElse(null);
    if (cf == null || cf.getStatus() != FileDownloadStatus.DOWNLOADING) return;
    cf.recordPoll();
    Instant downloadingStartedAt = cf.getDownloadingAt() != null ? cf.getDownloadingAt() : cf.getSubmittedAt() != null ? cf.getSubmittedAt() : cf.getCreatedAt();
    if (downloadingStartedAt.plus(downloadTimeout).isBefore(Instant.now())) {
      cf.markFailed();
    } else {
      String infoHash = cf.getTorrent().getEffectiveHash();
      Torrent torrent = cf.getTorrent();
      if (torrentClient.getFiles(infoHash).isEmpty()) {
        java.util.Optional<String> qbtState = torrentClient.getTorrentState(infoHash);
        if ("metaDL".equals(qbtState.orElse(null))) {
          java.util.Optional<Instant> addedOn = torrentClient.getTorrentAddedOn(infoHash);
          if (addedOn.isPresent() && addedOn.get().plus(fetchingMetadataTimeout).isBefore(Instant.now())) {
            log.warn("Torrent [{}] stuck in metaDL beyond timeout, marking cachedFile [{}] as failed", infoHash, cf.getId());
            cf.markFailed();
            cachedFileRepository.save(cf);
            return;
          }
          log.warn("Torrent [{}] in metaDL state, waiting for metadata", infoHash);
          cachedFileRepository.save(cf);
          return;
        }
        log.warn("Torrent [{}] missing from qBittorrent during download — re-adding", infoHash);
        if (torrent.getTorrentS3Key() != null) {
          try {
            torrentClient.addTorrent(infoHash, objectStorageClient.download(torrent.getTorrentS3Key()));
          } catch (software.amazon.awssdk.services.s3.model.NoSuchKeyException e) {
            log.warn("Torrent [{}] .torrent file missing from S3, clearing s3Key and falling back to downloadUrl", infoHash);
            torrent.setTorrentS3Key(null);
            if (torrent.getDownloadUrl() != null) {
              torrentClient.addTorrent(infoHash, torrent.getDownloadUrl());
            }
          }
        } else if (torrent.getDownloadUrl() != null) {
          torrentClient.addTorrent(infoHash, torrent.getDownloadUrl());
        }
        try {
          List<Integer> allIndices = torrent.getFiles().stream().map(TorrentFile::index).toList();
          torrentClient.disableAllFiles(infoHash, allIndices);
        } catch (org.springframework.web.client.HttpClientErrorException.Conflict e) {
          log.warn("Torrent [{}] metadata not yet ready after re-add, will retry next cycle", infoHash);
          cachedFileRepository.save(cf);
          return;
        }
      } else {
        var currentProgress = torrentClient.getFileProgress(infoHash, cf.getFileIndex());
        if (currentProgress.progress() >= 1.0f) {
          cf.updateProgress(1.0f);
          String relativePath = torrentClient.getRelativeFilePath(infoHash, cf.getFileIndex());
          String fileUrl = downloadsBaseUrl + "/" + relativePath;
          // Already read early (through TorBox): no need to probe again
          String metadata = cf.getMetadata() != null ? cf.getMetadata() : runFfprobe(fileUrl);
          cf.markDownloaded(relativePath, metadata);
          log.info("CachedFile [{}] downloaded, metadata={}", cf.getId(), metadata != null ? "captured" : "unavailable");
          startTransferIfRequested(cf);
          cachedFileRepository.save(cf);
          boolean anyActive = cachedFileRepository.existsByTorrentIdAndStatusIn(cf.getTorrent().getId(), ACTIVE_STATUSES);
          if (!anyActive) {
            torrentClient.removeTorrent(cf.getTorrent().getEffectiveHash(), true);
          }
          return;
        }
        java.util.Optional<String> state = torrentClient.getTorrentState(infoHash);
        if (state.map(s -> s.startsWith("stopped") || s.startsWith("paused")).orElse(false)) {
          log.info("Torrent [{}] is in stopped state — disabling all files before enabling target", infoHash);
          List<Integer> allIndices = torrent.getFiles().stream().map(TorrentFile::index).toList();
          torrentClient.disableAllFiles(infoHash, allIndices);
        }
      }
      long fileSizeBytes = cf.getTorrent().getFiles().stream()
          .filter(f -> f.index() == cf.getFileIndex())
          .mapToLong(TorrentFile::sizeBytes)
          .findFirst()
          .orElse(0L);
      float progress = cf.getProgress() != null ? cf.getProgress() : 0f;
      long remainingBytes = (long) (fileSizeBytes * (1 - progress));
      long freeSpace = torrentClient.getFreeSpaceBytes();
      if (freeSpace - remainingBytes < minFreeSpaceBytes) {
        log.warn("Not enough disk space to enable file for cachedFile=[{}]: freeSpace={} remainingBytes={} minFree={}",
            cf.getId(), freeSpace, remainingBytes, minFreeSpaceBytes);
        cachedFileRepository.save(cf);
        return;
      }
      torrentClient.enableFile(infoHash, cf.getFileIndex());
      var fileProgress = torrentClient.getFileProgress(infoHash, cf.getFileIndex());
      cf.updateProgress(fileProgress.progress());
      if (fileProgress.progress() >= 1.0f) {
        String relativePath = torrentClient.getRelativeFilePath(infoHash, cf.getFileIndex());
        String fileUrl = downloadsBaseUrl + "/" + relativePath;
        // Already read early (through TorBox): no need to probe again
        String metadata = cf.getMetadata() != null ? cf.getMetadata() : runFfprobe(fileUrl);
        cf.markDownloaded(relativePath, metadata);
        log.info("CachedFile [{}] downloaded, metadata={}", cf.getId(), metadata != null ? "captured" : "unavailable");
        startTransferIfRequested(cf);
      }
    }
    cachedFileRepository.save(cf);
    if (cf.getStatus() != FileDownloadStatus.DOWNLOADING) {
      boolean anyActive = cachedFileRepository.existsByTorrentIdAndStatusIn(cf.getTorrent().getId(), ACTIVE_STATUSES);
      if (!anyActive) {
        torrentClient.removeTorrent(cf.getTorrent().getEffectiveHash(), true);
      }
    }
  }

  @Transactional
  public void pollDownloadedFile(String cachedFileIdStr) {
    Long cachedFileId = TSIDValidator.validate(cachedFileIdStr);
    CachedFile cf = cachedFileRepository.findById(cachedFileId).orElse(null);
    if (cf == null || cf.getStatus() != FileDownloadStatus.DOWNLOADED) return;
    if (cachedFileClaimRepository.existsByCachedFile_IdAndCacheRequestedTrue(cf.getId())) {
      // Caching was requested but the transfer didn't start yet (or failed to start): retry every
      // poll and keep the local file until it does, regardless of the DOWNLOADED TTL.
      startTransfer(cf);
      cachedFileRepository.save(cf);
      return;
    }
    if (cf.getDownloadedAt() != null && cf.getDownloadedAt().plus(downloadedFileTtl).isBefore(Instant.now())) {
      log.info("CachedFile [{}] DOWNLOADED TTL expired, marking done", cf.getId());
      long sizeBytes = cf.getTorrent().getFiles().stream()
          .filter(f -> f.index() == cf.getFileIndex())
          .mapToLong(TorrentFile::sizeBytes)
          .findFirst()
          .orElse(0L);
      cf.markDoneLocal(cf.getPath(), sizeBytes);
      cachedFileRepository.save(cf);
      boolean anyActive = cachedFileRepository.existsByTorrentIdAndStatusIn(cf.getTorrent().getId(), ACTIVE_STATUSES);
      if (!anyActive) {
        torrentClient.removeTorrent(cf.getTorrent().getEffectiveHash(), true);
      }
    }
  }

  private String runFfprobe(String absolutePath) {
    try {
      Process process = new ProcessBuilder(
          "ffprobe", "-v", "error", "-print_format", "json", "-show_format", "-show_streams", absolutePath)
          .redirectErrorStream(true)
          .start();
      String output = new String(process.getInputStream().readAllBytes());
      int exitCode = process.waitFor();
      if (exitCode != 0) {
        log.warn("ffprobe exited with code {} for path [{}]: {}", exitCode, absolutePath, output);
        return null;
      }
      return output;
    } catch (Exception e) {
      log.warn("ffprobe failed for path [{}]: {}", absolutePath, e.getMessage());
      return null;
    }
  }

  private TorrentDownload findTorrentDownload(String idStr, String accountIdStr) {
    return torrentDownloadRepository.findByIdAndAccount_Id(TSIDValidator.validate(idStr), TSIDValidator.validate(accountIdStr))
        .orElseThrow(ResourceNotFoundException::new);
  }

  private FileDownloadDTO toDTO(CachedFile cf) {
    return toDTO(cf, false);
  }

  private FileDownloadDTO toDTO(CachedFile cf, boolean cacheRequested) {
    String signedUrl = cf.getStatus() == FileDownloadStatus.DONE && cf.isStoredInS3()
        ? objectStorageClient.generateSignedUrl(s3Key(cf))
        : null;
    return FileDownloadDTO.from(cf, signedUrl, cacheRequested);
  }

  private boolean isCacheRequested(CachedFile cf, Long accountId) {
    return cachedFileClaimRepository.findByCachedFile_IdAndAccount_Id(cf.getId(), accountId)
        .map(CachedFileClaim::isCacheRequested)
        .orElse(false);
  }

  private void expireIfS3Missing(CachedFile cf) {
    if (cf.getStatus() != FileDownloadStatus.DONE || !cf.isStoredInS3()) return;
    if (objectStorageClient.getSize(s3Key(cf)).isEmpty()) {
      log.warn("S3 object missing for cachedFile=[{}] s3Key=[{}], expiring", cf.getId(), s3Key(cf));
      cf.expireS3();
      cachedFileRepository.save(cf);
    }
  }

  private String s3Key(CachedFile cf) {
    return cf.getS3Key() != null ? cf.getS3Key() : cf.getPath();
  }

  private static String extension(String path) {
    if (path == null) return "";
    int dot = path.lastIndexOf('.');
    int slash = path.lastIndexOf('/');
    return (dot > slash && dot >= 0) ? path.substring(dot) : "";
  }

  private static Duration max(Duration a, Duration b) {
    return a.compareTo(b) >= 0 ? a : b;
  }
}
