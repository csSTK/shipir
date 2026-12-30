import { Archive, Pencil, Trash2 } from 'lucide-react'
import { useEffect, useId, useRef, useState, type FormEvent } from 'react'
import { Button, ConfirmDialog, Dialog, IconButton, Select, TextField } from '../../shared/ui/index.ts'
import type { Volume } from './api.ts'
import { ApiError } from '../../shared/api/client.ts'
import {
  describeBackupError,
  type BackupSchedule,
  useBackupSchedules,
  useCreateSchedule,
  useDeleteSchedule,
  useUpdateSchedule,
} from './backup.ts'
import { StoredBackupsDialog } from './StoredBackupsDialog.tsx'
import { LastBackupBadge } from './LastBackupBadge.tsx'
import { useTranslation } from 'react-i18next'
import { Trans } from '../../shared/i18n/Trans.tsx'
import i18n from 'i18next'
import './VolumeBackup.css'

interface Props {
  hostId: string
  /** Undefined while the volumes are still loading. */
  volumes: Volume[] | undefined
  initialVolume?: string
  onClose: () => void
  onDone?: (message: string) => void
}

const rangeError = (raw: string, max: number) => {
  const n = Number(raw)
  return Number.isInteger(n) && n >= 1 && n <= max ? null : i18n.t('volumes:BackupSchedulesDialog.enter1ToMaxHours', { max })
}

const intervalRangeError = (raw: string) => rangeError(raw, 8760)
const keepRangeError = (raw: string) => {
  const n = Number(raw)
  return Number.isInteger(n) && n >= 1 && n <= 100 ? null : i18n.t('volumes:BackupSchedulesDialog.enter1To100Backups')
}

interface EditFormProps {
  /** Held by the dialog, which must not be left (nor another row edited) until the save is answered. */
  update: ReturnType<typeof useUpdateSchedule>
  schedule: BackupSchedule
  onSaved: () => void
  onCancel: () => void
  onGone: (message: string) => void
}

/** Interval and keep count of one schedule, edited in place of its row. */
function ScheduleEditForm({ update, schedule, onSaved, onCancel, onGone }: EditFormProps) {
  const { t } = useTranslation('volumes')
  const [interval, setIntervalHours] = useState(String(schedule.intervalHours))
  const [keep, setKeep] = useState(String(schedule.keepCount))
  const [touched, setTouched] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const intervalInput = useRef<HTMLInputElement>(null)
  const titleId = useId()
  const intervalError = intervalRangeError(interval)
  const keepError = keepRangeError(keep)

  // on opening, and after a refused save (the disabled Save button has lost focus by then)
  useEffect(() => {
    intervalInput.current?.focus()
  }, [error])

  function submit(e: FormEvent) {
    e.preventDefault()
    setTouched(true)
    if (intervalError || keepError) return
    setError(null)
    update.mutate(
      { id: schedule.id, intervalHours: Number(interval), keepCount: Number(keep) },
      {
        onSuccess: onSaved,
        onError: (err) => {
          if (err instanceof ApiError && err.code === 'SCHEDULE_NOT_FOUND') onGone(describeBackupError(err))
          else setError(describeBackupError(err))
        },
      },
    )
  }

  return (
    <form className="ui-form vbackup__edit" aria-labelledby={titleId} onSubmit={submit} noValidate>
      <strong id={titleId}>{t('BackupSchedulesDialog.editScheduleForVolumename', { volumeName: schedule.volumeName })}</strong>
      <div className="vbackup__row">
        <TextField ref={intervalInput} label={t('BackupSchedulesDialog.intervalHours')} type="number" min={1} max={8760} value={interval} onChange={(e) => setIntervalHours(e.target.value)} error={touched ? intervalError : null} />
        <TextField label={t('BackupSchedulesDialog.keepNewest')} help={t('BackupSchedulesDialog.aLowerNumberDeletesOlderBackups')} type="number" min={1} max={100} value={keep} onChange={(e) => setKeep(e.target.value)} error={touched ? keepError : null} />
      </div>
      {error && (
        <p role="alert" className="ui-error">
          {error}
        </p>
      )}
      <div className="ui-dialog-actions">
        <Button variant="ghost" onClick={onCancel} disabled={update.isPending}>
          {t('BackupSchedulesDialog.cancel')}
        </Button>
        <Button variant="primary" type="submit" loading={update.isPending}>
          {t('BackupSchedulesDialog.save')}
        </Button>
      </div>
    </form>
  )
}

/** Lists the environment's backup schedules and adds, edits or removes them. */
export function BackupSchedulesDialog({ hostId, volumes, initialVolume, onClose, onDone }: Props) {
  const { t } = useTranslation('volumes')
  const schedules = useBackupSchedules(hostId)
  const create = useCreateSchedule(hostId)
  const remove = useDeleteSchedule(hostId)
  const update = useUpdateSchedule(hostId)
  const [pickedVolume, setVolume] = useState<string | null>(null)
  const volumeList = volumes ?? []
  const volume = pickedVolume ?? initialVolume ?? volumeList[0]?.name ?? ''
  const [interval, setIntervalHours] = useState('24')
  const [keep, setKeep] = useState('7')
  const [touched, setTouched] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [storedFor, setStoredFor] = useState<string | null>(null)
  const [deleting, setDeleting] = useState<BackupSchedule | null>(null)
  const [editingId, setEditingId] = useState<string | null>(null)
  const [announcement, setAnnouncement] = useState('')
  /** Error about a schedule whose row is gone; it takes focus, as the row that had it no longer exists. */
  const [goneError, setGoneError] = useState<string | null>(null)
  const goneAlert = useRef<HTMLParagraphElement>(null)
  const editButtons = useRef(new Map<string, HTMLButtonElement>())
  const refocusId = useRef<string | null>(null)

  const intervalError = intervalRangeError(interval)
  const keepError = keepRangeError(keep)

  useEffect(() => {
    if (editingId || !refocusId.current) return
    editButtons.current.get(refocusId.current)?.focus()
    refocusId.current = null
  }, [editingId])

  useEffect(() => {
    goneAlert.current?.focus()
  }, [goneError])

  function startEditing(id: string) {
    setAnnouncement('')
    setGoneError(null)
    setEditingId(id)
  }

  function stopEditing(id: string) {
    refocusId.current = id
    setEditingId(null)
  }
  const selected = volumeList.find((v) => v.name === volume)

  function submit(e: FormEvent) {
    e.preventDefault()
    setTouched(true)
    if (!volume || intervalError || keepError) return
    setError(null)
    create.mutate(
      { volumeName: volume, intervalHours: Number(interval), keepCount: Number(keep) },
      { onError: (err) => setError(describeBackupError(err)) },
    )
  }

  return (
    <Dialog size="lg" open dismissible={!update.isPending} onOpenChange={(open) => !open && onClose()} title={t('BackupSchedulesDialog.backupSchedules')} description={t('BackupSchedulesDialog.automaticBackupsAreStoredOn')}>
      <div className="vbackup__stack">
        {schedules.isPending ? (
          <p className="ui-hint">{t('BackupSchedulesDialog.loading')}</p>
        ) : schedules.error ? (
          <p role="alert" className="ui-error">
            {describeBackupError(schedules.error)}
          </p>
        ) : schedules.data.length === 0 ? (
          <p className="ui-hint">{t('BackupSchedulesDialog.noSchedulesYet')}</p>
        ) : (
          <ul className="vbackup__list">
            {schedules.data.map((s) =>
              s.id === editingId ? (
                <li key={s.id} className="vbackup__item">
                  <ScheduleEditForm
                    update={update}
                    schedule={s}
                    onSaved={() => {
                      setAnnouncement(t('BackupSchedulesDialog.scheduleForVolumenameUpdated', { volumeName: s.volumeName }))
                      stopEditing(s.id)
                    }}
                    onCancel={() => stopEditing(s.id)}
                    onGone={(message) => {
                      setEditingId(null)
                      setGoneError(message)
                    }}
                  />
                </li>
              ) : (
                <li key={s.id} className="vbackup__item">
                  <div className="vbackup__item-text">
                    <Trans t={t} i18nKey="BackupSchedulesDialog.volumenameEveryIntervalhoursHKeep" values={{ volumeName: s.volumeName, intervalHours: s.intervalHours, keepCount: s.keepCount }} components={{ strong: <strong />, span: <span className="ui-hint" /> }} />
                  </div>
                  <LastBackupBadge status={s.lastStatus} at={s.lastRunAt} />
                  <div className="vbackup__actions">
                    <IconButton
                      ref={(node) => {
                        if (node) editButtons.current.set(s.id, node)
                        else editButtons.current.delete(s.id)
                      }}
                      icon={Pencil}
                      aria-label={t('BackupSchedulesDialog.editScheduleForVolumename', { volumeName: s.volumeName })}
                      disabled={update.isPending}
                      onClick={() => startEditing(s.id)}
                    />
                    <IconButton
                      icon={Archive}
                      aria-label={t('BackupSchedulesDialog.storedBackupsOfVolumename', { volumeName: s.volumeName })}
                      onClick={() => setStoredFor(s.volumeName)}
                    />
                    <IconButton
                      icon={Trash2}
                      variant="danger"
                      aria-label={t('BackupSchedulesDialog.deleteScheduleForVolumename', { volumeName: s.volumeName })}
                      onClick={() => setDeleting(s)}
                    />
                  </div>
                </li>
              ),
            )}
          </ul>
        )}

        {goneError && (
          <p ref={goneAlert} tabIndex={-1} role="alert" className="ui-error">
            {goneError}
          </p>
        )}
        <p role="status" className="visually-hidden">
          {announcement}
        </p>

        <form className="ui-form" onSubmit={submit} noValidate>
          <Select label={t('BackupSchedulesDialog.volume')} value={volume} onChange={(e) => setVolume(e.target.value)}>
            {volumeList.map((v) => (
              <option key={v.name} value={v.name}>
                {v.name}
              </option>
            ))}
          </Select>
          {volumes?.length === 0 && <p className="ui-hint">{t('BackupSchedulesDialog.noVolumesYet')}</p>}
          {selected?.inUse && <p className="ui-hint">{t('BackupSchedulesDialog.thisVolumeIsInUse')}</p>}
          <div className="vbackup__row">
            <TextField label={t('BackupSchedulesDialog.intervalHours')} type="number" min={1} max={8760} value={interval} onChange={(e) => setIntervalHours(e.target.value)} error={touched ? intervalError : null} />
            <TextField label={t('BackupSchedulesDialog.keepNewest')} type="number" min={1} max={100} value={keep} onChange={(e) => setKeep(e.target.value)} error={touched ? keepError : null} />
          </div>
          {error && (
            <p role="alert" className="ui-error">
              {error}
            </p>
          )}
          <div className="ui-dialog-actions">
            <Button variant="ghost" onClick={onClose} disabled={update.isPending}>
              {t('BackupSchedulesDialog.close')}
            </Button>
            <Button variant="primary" type="submit" disabled={volumeList.length === 0} loading={create.isPending}>
              {t('BackupSchedulesDialog.addSchedule')}
            </Button>
          </div>
        </form>
      </div>
      {storedFor && (
        <StoredBackupsDialog
          hostId={hostId}
          volume={storedFor}
          inUse={volumeList.find((v) => v.name === storedFor)?.inUse}
          volumeMissing={volumes !== undefined && !volumes.some((v) => v.name === storedFor)}
          onDone={(message) => {
            onDone?.(message)
            onClose()
          }}
          onClose={() => setStoredFor(null)}
        />
      )}
      {deleting && (
        <ConfirmDialog
          open
          danger
          onOpenChange={(open) => !open && setDeleting(null)}
          title={t('BackupSchedulesDialog.deleteScheduleForVolumenameQuestion', { volumeName: deleting.volumeName })}
          confirmLabel={t('BackupSchedulesDialog.delete')}
          loading={remove.isPending}
          onConfirm={() =>
            remove.mutate(deleting.id, {
              onSuccess: () => setDeleting(null),
              onError: (err) => {
                setDeleting(null)
                setError(describeBackupError(err))
              },
            })
          }
        >
          {t('BackupSchedulesDialog.theScheduleAndAllItsStoredBackups')}
        </ConfirmDialog>
      )}
    </Dialog>
  )
}
