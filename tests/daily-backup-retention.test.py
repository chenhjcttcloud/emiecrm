"""All cleanup mutations are confined to disposable directories."""
import fcntl
import gzip
import hashlib
import importlib.util
import os
from pathlib import Path
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location('daily_retention', ROOT / 'deploy/cloud/prune_daily_backups.py')
RETENTION = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(RETENTION)


class DailyBackupRetentionTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.directory = Path(self.temporary.name) / 'daily'
        self.directory.mkdir()
        self.addCleanup(self.temporary.cleanup)

    def backup(self, day, checksum=True):
        name = 'emiecrm_prod-202612{:02d}-033000.sql.gz'.format(day)
        path = self.directory / name
        path.write_bytes(gzip.compress(('fixture SQL for day ' + str(day)).encode()))
        if checksum:
            path.with_name(name + '.sha256').write_text(hashlib.sha256(path.read_bytes()).hexdigest()
                                                       + '  backups/daily/' + name + '\n')
        return path

    def test_default_dry_run_retains_three_and_does_not_delete(self):
        files = [self.backup(day) for day in range(1, 6)]
        result = RETENTION.prune(str(self.directory))
        self.assertEqual('dry_run', result['status'])
        self.assertEqual([p.name for p in reversed(files[2:])], result['retained'])
        self.assertEqual([p.name for p in files[:2]], result['eligible'])
        self.assertEqual([], result['deleted'])
        self.assertTrue(all(p.exists() for p in files))

    def test_apply_removes_only_old_backup_and_its_checksum(self):
        files = [self.backup(day) for day in range(1, 6)]
        result = RETENTION.prune(str(self.directory), apply=True)
        self.assertEqual([p.name for p in files[:2]], result['deleted'])
        self.assertGreater(result['bytesDeleted'], 0)
        for path in files[:2]:
            self.assertFalse(path.exists())
            self.assertFalse(path.with_name(path.name + '.sha256').exists())
        self.assertTrue(all(p.exists() for p in files[2:]))

    def test_no_backups_or_fewer_than_three_never_prune(self):
        self.assertEqual('insufficient_valid_backups', RETENTION.prune(str(self.directory), apply=True)['status'])
        files = [self.backup(day) for day in [1, 2]]
        result = RETENTION.prune(str(self.directory), apply=True)
        self.assertEqual('insufficient_valid_backups', result['status'])
        self.assertEqual([], result['deleted'])
        self.assertTrue(all(path.exists() for path in files))

    def test_corrupt_newest_is_preserved_and_three_verified_older_dumps_are_kept(self):
        files = [self.backup(day) for day in range(1, 6)]
        files[-1].write_bytes(b'not gzip data')
        result = RETENTION.prune(str(self.directory), apply=True)
        self.assertEqual([files[0].name], result['deleted'])
        self.assertTrue(files[-1].exists())
        self.assertEqual([p.name for p in reversed(files[1:4])], result['retained'])
        self.assertEqual(files[-1].name, result['skipped'][0]['name'])

    def test_checksum_mismatch_prevents_pruning_when_not_enough_good_dumps_remain(self):
        files = [self.backup(day) for day in range(1, 4)]
        files[-1].with_name(files[-1].name + '.sha256').write_text('0' * 64 + '  ' + files[-1].name + '\n')
        result = RETENTION.prune(str(self.directory), apply=True)
        self.assertEqual('insufficient_valid_backups', result['status'])
        self.assertEqual([], result['deleted'])
        self.assertTrue(all(path.exists() for path in files))

    def test_complete_gzip_without_checksum_can_be_retained(self):
        files = [self.backup(day, checksum=False) for day in range(1, 5)]
        result = RETENTION.prune(str(self.directory), apply=True)
        self.assertEqual([files[0].name], result['deleted'])
        self.assertTrue(all(path.exists() for path in files[1:]))

    def test_nonmatching_files_partial_invalid_dates_directories_and_symlinks_survive(self):
        files = [self.backup(day) for day in range(1, 5)]
        names = ['original-migration.sql.gz', 'emiecrm_prod-20261205-033000.sql.gz.partial',
                 'emiecrm_prod-20261399-033000.sql.gz']
        for name in names:
            (self.directory / name).write_bytes(b'keep me')
        target = self.directory / 'original-input'
        target.write_bytes(b'original data')
        link = self.directory / 'emiecrm_prod-20261206-033000.sql.gz'
        link.symlink_to(target)
        nested = self.directory / 'emiecrm_prod-20261207-033000.sql.gz'
        nested.mkdir()
        result = RETENTION.prune(str(self.directory), apply=True)
        self.assertEqual([files[0].name], result['deleted'])
        self.assertTrue(link.is_symlink())
        self.assertTrue(nested.is_dir())
        self.assertEqual(b'original data', target.read_bytes())
        self.assertTrue(all((self.directory / name).exists() for name in names))

    def test_symlink_checksum_prevents_deleting_old_backup_and_link(self):
        files = [self.backup(day) for day in range(1, 5)]
        checksum = files[0].with_name(files[0].name + '.sha256')
        checksum.unlink()
        target = self.directory / 'original-checksum'
        target.write_text('preserve me')
        checksum.symlink_to(target)
        result = RETENTION.prune(str(self.directory), apply=True)
        self.assertEqual([], result['deleted'])
        self.assertTrue(files[0].exists())
        self.assertTrue(checksum.is_symlink())
        self.assertEqual('preserve me', target.read_text())

    def test_symbolic_directory_and_lock_are_rejected(self):
        link = Path(self.temporary.name) / 'link'
        link.symlink_to(self.directory, target_is_directory=True)
        with self.assertRaises(OSError):
            RETENTION.prune(str(link), apply=True)
        lock = self.directory / '.daily-retention.lock'
        outside = Path(self.temporary.name) / 'outside-lock'
        outside.write_text('unchanged')
        lock.symlink_to(outside)
        with self.assertRaises(OSError):
            RETENTION.prune(str(self.directory), apply=True)
        self.assertEqual('unchanged', outside.read_text())

    def test_concurrent_cleanup_does_nothing(self):
        files = [self.backup(day) for day in range(1, 5)]
        with (self.directory / '.daily-retention.lock').open('w') as lock:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            result = RETENTION.prune(str(self.directory), apply=True)
            self.assertEqual('skipped_locked', result['status'])
        self.assertTrue(all(path.exists() for path in files))

    def test_modified_retained_file_aborts_before_any_deletion(self):
        files = [self.backup(day) for day in range(1, 5)]
        original = RETENTION.unchanged
        def changed(directory_fd, record):
            if record['name'] == files[-1].name:
                return False
            return original(directory_fd, record)
        RETENTION.unchanged = changed
        try:
            with self.assertRaisesRegex(ValueError, 'no cleanup performed'):
                RETENTION.prune(str(self.directory), apply=True)
        finally:
            RETENTION.unchanged = original
        self.assertTrue(all(path.exists() for path in files))

    def test_keep_must_be_positive(self):
        self.backup(1)
        with self.assertRaises(ValueError):
            RETENTION.prune(str(self.directory), keep=0, apply=True)


if __name__ == '__main__':
    unittest.main()
