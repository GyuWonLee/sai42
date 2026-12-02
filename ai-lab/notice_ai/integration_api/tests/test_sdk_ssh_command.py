from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest

from notice_ai.integration_api.sdk_ssh_worker import ssh_command


class Command(unittest.TestCase):
    def args(self, config=None):
        return SimpleNamespace(ssh_config=config,ssh_key='existing-key.pem',known_hosts='known_hosts',
            host='existing-ai-route',helper='/approved/queue.py',queue_root='/private/queue')

    def test_existing_direct_route_keeps_key_and_host_verification(self):
        command=ssh_command(self.args())
        self.assertNotIn('-F',command)
        for setting in ('BatchMode=yes','IdentitiesOnly=yes','StrictHostKeyChecking=yes','UserKnownHostsFile=known_hosts'):
            self.assertIn(setting,command)
        self.assertEqual(command[-2],'existing-ai-route')

    def test_proxy_config_is_one_local_argument_and_does_not_disable_verification(self):
        with tempfile.TemporaryDirectory() as directory:
            config=Path(directory)/'operator config'
            config.write_text('Host existing-ai-route\n  ProxyJump existing-backend\n')
            command=ssh_command(self.args(str(config)))
            self.assertEqual(command[:4],['ssh','-T','-F',str(config)])
            self.assertIn('StrictHostKeyChecking=yes',command)
            self.assertIn('IdentitiesOnly=yes',command)
            self.assertNotIn('ForwardAgent=yes',command)

    def test_missing_or_relative_config_fails_before_ssh(self):
        for config in ('relative-config',str(Path(tempfile.gettempdir())/'missing-sdk-config-01a1d403')):
            with self.subTest(config=config),self.assertRaisesRegex(ValueError,'SSH_CONFIG_FILE_REQUIRED'):
                ssh_command(self.args(config))
