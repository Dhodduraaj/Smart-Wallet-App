import React, { useState, useEffect } from 'react';
import {
  Box,
  Chip,
  Tooltip,
  CircularProgress,
  Dialog,
  DialogTitle,
  DialogContent,
  DialogActions,
  Button,
  Typography,
  Stack,
  Divider,
} from '@mui/material';
import {
  CloudDoneOutlined,
  CloudQueueOutlined,
  CloudOffOutlined,
  SyncProblemOutlined,
} from '@mui/icons-material';
import { getSyncStatus, resolveReviewOperation } from '../lib/syncQueue';
import { manualUnifiedSync } from '../lib/sync';

export default function SyncStatusIndicator({ compact = false, isSyncing = false, isUploading = false, isDownloading = false, onTriggerSync = null }) {
  const [syncInfo, setSyncInfo] = useState(getSyncStatus());
  const [isManualSyncing, setIsManualSyncing] = useState(false);
  const [reviewOpen, setReviewOpen] = useState(false);

  useEffect(() => {
    const handleStatusChange = (e) => {
      setSyncInfo(e.detail || getSyncStatus());
    };

    window.addEventListener('sync-status-changed', handleStatusChange);
    return () => {
      window.removeEventListener('sync-status-changed', handleStatusChange);
    };
  }, []);

  const handleManualSync = async (e) => {
    e?.stopPropagation?.();
    if (syncInfo.status === 'SYNCING' || isSyncing || isManualSyncing || isUploading || isDownloading) return;
    if (syncInfo.reviewCount > 0 && !reviewOpen) {
      // First attempt automatic reconciliation with authoritative cloud records
      setIsManualSyncing(true);
      try {
        await manualUnifiedSync();
      } finally {
        setIsManualSyncing(false);
      }
      const after = getSyncStatus();
      setSyncInfo(after);
      if (after.reviewCount > 0) {
        setReviewOpen(true);
      }
      return;
    }
    if (onTriggerSync) {
      return onTriggerSync(e);
    }
    setIsManualSyncing(true);
    try {
      await manualUnifiedSync();
    } finally {
      setIsManualSyncing(false);
    }
  };

  const handleResolve = async (opId, action) => {
    if (action === 'dismiss') {
      const ok = typeof window === 'undefined' || window.confirm(
        'Dismiss this unsynchronized operation? Your existing cloud and local records will remain unchanged, and this action will be logged separately.'
      );
      if (!ok) return;
    }
    resolveReviewOperation(opId, action);
    const updated = getSyncStatus();
    setSyncInfo(updated);
    if (action === 'retry') {
      setIsManualSyncing(true);
      try {
        await manualUnifiedSync();
      } finally {
        setIsManualSyncing(false);
      }
      setSyncInfo(getSyncStatus());
    }
    if (getSyncStatus().reviewCount === 0) {
      setReviewOpen(false);
    }
  };

  const getStatusConfig = () => {
    if (isUploading || syncInfo.status === 'UPLOADING') {
      return {
        label: 'Uploading...',
        color: 'info',
        icon: <CircularProgress size={12} color="inherit" />,
        tooltip: 'Uploading local changes to cloud database...',
        clickable: false,
      };
    }
    if (isDownloading || syncInfo.status === 'DOWNLOADING') {
      return {
        label: 'Downloading...',
        color: 'info',
        icon: <CircularProgress size={12} color="inherit" />,
        tooltip: 'Downloading latest changes from cloud database...',
        clickable: false,
      };
    }
    const activeSync = syncInfo.status === 'SYNCING' || isManualSyncing;
    if (!syncInfo.isOnline || syncInfo.status === 'OFFLINE') {
      return {
        label: 'Offline',
        color: 'default',
        icon: <CloudOffOutlined sx={{ fontSize: 16 }} />,
        tooltip: 'Offline mode: Changes are saved locally and will sync when connected.',
        clickable: false,
      };
    }
    if (activeSync) {
      return {
        label: 'Syncing...',
        color: 'info',
        icon: <CircularProgress size={12} color="inherit" />,
        tooltip: 'Syncing transactions with cloud database...',
        clickable: false,
      };
    }
    if (syncInfo.reviewCount > 0 || syncInfo.status === 'NEEDS_REVIEW') {
      return {
        label: `Review (${syncInfo.reviewCount})`,
        color: 'warning',
        icon: <SyncProblemOutlined sx={{ fontSize: 16 }} />,
        tooltip: `${syncInfo.reviewCount} operation(s) need reconciliation. Click to reconcile or review.`,
        clickable: true,
      };
    }
    if (syncInfo.status === 'FAILED' || syncInfo.failedCount > 0) {
      const fCount = syncInfo.failedCount || syncInfo.pendingCount || 0;
      return {
        label: fCount > 0 ? `Failed (${fCount})` : 'Sync Failed',
        color: 'error',
        icon: <SyncProblemOutlined sx={{ fontSize: 16 }} />,
        tooltip: `Sync error: ${syncInfo.lastSyncError || 'Network issue'}. Click to retry.`,
        clickable: true,
      };
    }
    if (syncInfo.pendingCount > 0 || syncInfo.status === 'PENDING') {
      return {
        label: `${syncInfo.pendingCount} Pending`,
        color: 'warning',
        icon: <CloudQueueOutlined sx={{ fontSize: 16 }} />,
        tooltip: `${syncInfo.pendingCount} changes waiting to sync. Click to sync now.`,
        clickable: true,
      };
    }
    return {
      label: 'Synced',
      color: 'success',
      icon: <CloudDoneOutlined sx={{ fontSize: 16 }} />,
      tooltip: syncInfo.lastSyncTimestamp
        ? `All data synced to cloud (Last: ${new Date(syncInfo.lastSyncTimestamp).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })})`
        : 'All local changes synchronized with cloud database.',
      clickable: true,
    };
  };

  const config = getStatusConfig();
  const reviewItems = syncInfo.reviewItems || [];

  return (
    <>
      <Tooltip title={config.tooltip} arrow>
        <Box sx={{ display: 'inline-flex', alignItems: 'center' }}>
          <Chip
            size="small"
            icon={config.icon}
            label={compact ? (syncInfo.pendingCount > 0 ? `${syncInfo.pendingCount}` : undefined) : config.label}
            color={config.color}
            variant="outlined"
            onClick={config.clickable ? handleManualSync : undefined}
            sx={{
              height: 28,
              fontSize: '0.72rem',
              fontWeight: 600,
              cursor: config.clickable ? 'pointer' : 'default',
              borderRadius: '8px',
              px: compact ? 0.3 : 0.6,
              '& .MuiChip-icon': {
                ml: compact ? '4px' : '4px',
                mr: compact ? '4px' : '3px',
              },
              transition: 'all 0.2s ease',
              '&:hover': config.clickable ? {
                opacity: 0.9,
                transform: 'translateY(-1px)',
              } : {},
            }}
          />
        </Box>
      </Tooltip>

      <Dialog open={reviewOpen} onClose={() => setReviewOpen(false)} maxWidth="sm" fullWidth>
        <DialogTitle sx={{ fontWeight: 700 }}>
          Sync Review ({reviewItems.length})
        </DialogTitle>
        <DialogContent dividers>
          <Typography variant="body2" color="text.secondary" sx={{ mb: 2 }}>
            These legacy operations could not be confirmed automatically. Retry to sync idempotently or dismiss if already present in your records.
          </Typography>
          <Stack spacing={1.5} divider={<Divider flexItem />}>
            {reviewItems.map((op) => {
              const localAmt = op.payload?.amount ?? op.payload?.currentBalance ?? op.payload?.incomingMoney ?? op.payload?.outgoingMoney;
              const cloudAmt = op.cloudValue?.amount ?? op.cloudValue?.currentBalance ?? op.cloudValue?.incomingMoney ?? op.cloudValue?.outgoingMoney;
              const desc = op.payload?.description || op.payload?.details || op.payload?.accountName || op.payload?.name || op.entityId;
              const cloudDesc = op.cloudValue?.description || op.cloudValue?.details || op.cloudValue?.accountName || op.cloudValue?.name;
              const dateStr = op.payload?.date || op.createdAt || '';
              return (
                <Box key={op.id}>
                  <Typography variant="subtitle2" fontWeight={700}>
                    {op.entityType} • {op.operationType}
                  </Typography>
                  <Typography variant="body2">
                    <strong>Local:</strong> {desc}{localAmt !== undefined ? ` — ₹${localAmt}` : ''}
                  </Typography>
                  {op.cloudValue ? (
                    <Typography variant="body2" color="info.main">
                      <strong>Cloud:</strong> {cloudDesc || desc}{cloudAmt !== undefined ? ` — ₹${cloudAmt}` : ''}
                    </Typography>
                  ) : (
                    <Typography variant="caption" color="text.secondary" display="block">
                      <strong>Cloud:</strong> Not found on server
                    </Typography>
                  )}
                  {dateStr && (
                    <Typography variant="caption" color="text.secondary" display="block">
                      {new Date(dateStr).toLocaleString()}
                    </Typography>
                  )}
                  <Typography variant="caption" color="warning.main" display="block" sx={{ mt: 0.3 }}>
                    {op.reviewReason || op.lastError || 'Needs confirmation'}
                  </Typography>
                  <Stack direction="row" spacing={1} sx={{ mt: 1 }}>
                    <Button size="small" variant="contained" onClick={() => handleResolve(op.id, 'retry')}>
                      Retry Sync
                    </Button>
                    <Button size="small" variant="outlined" color="inherit" onClick={() => handleResolve(op.id, 'dismiss')}>
                      Dismiss
                    </Button>
                  </Stack>
                </Box>
              );
            })}
          </Stack>
        </DialogContent>
        <DialogActions>
          <Button onClick={() => setReviewOpen(false)}>Close</Button>
        </DialogActions>
      </Dialog>
    </>
  );
}
