"""Guards on the tool that permanently destroys VMs and their disks.

Two questions only. Does it destroy something the operator meant to keep, and does it
report as destroyed something that survived?

A third has been added by experience: does it find anything at all? The tool defaulted to
the name prefix "jenkins-ci-" long after the plugin started naming clones
"xcpng-<template>-<uuid8>", so it matched none of them, printed "nothing to reap" and
exited 0 while the VMs it exists to catch held pool memory and SR space. Selection is now
by the marker the plugin stamps on each clone, and the first test below is that regression.
"""

import types

import pytest

import reaper
from fakes import FakeXapi, vm_record
from xapi import XapiError

# What the plugin actually names its clones, and the cloud that owns them.
PLUGIN_VM = "xcpng-jenkins-golden-debian-518ab396"
CLOUD = "xcpng-lab"


@pytest.fixture
def pool(monkeypatch):
    """Install a fake pool and return it. Nothing here can reach a hypervisor."""

    def _pool(
        records,
        stuck=(),
        vdis_after=None,
        argv=("reaper.py", "--apply", "--include-live"),
        **fake_kwargs,
    ):
        fake = FakeXapi(records=records, stuck=stuck, vdis_after=vdis_after, **fake_kwargs)
        monkeypatch.setattr(reaper, "Xapi", lambda *a, **k: fake)
        monkeypatch.setattr(reaper.sys, "argv", list(argv))
        return fake

    return _pool


def test_a_vm_the_plugin_provisioned_is_found_by_default(pool):
    """The regression. A default run must see a real plugin-provisioned clone.

    Named as the plugin names them, which is nothing like the old "jenkins-ci-" prefix, and
    marked as the plugin marks them. Under the prefix default this VM matched nothing and the
    tool reported success while it leaked.
    """
    fake = pool({"vm-leaked": vm_record(PLUGIN_VM, owner=CLOUD)})
    assert reaper.main() == 0
    assert fake.destroyed == [
        "vm-leaked"
    ], "the reaper cannot see the VMs it exists to catch"


def test_an_unmarked_vm_is_never_touched_however_it_is_named(pool):
    """The marker, not the name, is what condemns a VM.

    Every VM here is named to defeat a name-based filter: the golden image every future
    provision depends on shares the plugin's own "xcpng-" prefix, and one is named exactly
    like a plugin clone but was never stamped. None of them is the plugin's to destroy.
    """
    fake = pool(
        {
            "vm-golden": vm_record("xcpng-golden-debian"),
            "vm-impostor": vm_record(PLUGIN_VM),
            "vm-probe": vm_record("jenkins-ci-probe-2"),
            "vm-prod": vm_record("production-db"),
            "vm-mine": vm_record("xcpng-agent-of-another-tool", owner=CLOUD),
        }
    )
    assert reaper.main() == 0
    assert fake.destroyed == ["vm-mine"], "an unmarked VM was destroyed"


def test_cloud_filter_selects_only_that_clouds_vms(pool):
    """Two XCP-ng clouds can share a pool; one must not reap the other's agents."""
    fake = pool(
        {
            "vm-ours": vm_record("xcpng-a-1111", owner=CLOUD),
            "vm-theirs": vm_record("xcpng-b-2222", owner="some-other-cloud"),
        },
        argv=("reaper.py", "--apply", "--include-live", "--cloud", CLOUD),
    )
    assert reaper.main() == 0
    assert fake.destroyed == ["vm-ours"]


def test_a_vm_leaked_by_an_xo_cloud_is_found_by_default(pool):
    """#231. The XO backend cannot write other_config, so it tags the clone instead. Before
    the reaper read tags it listed this VM as "nothing to reap" and left it holding its disk.
    """
    fake = pool(
        {
            "vm-xo-leaked": vm_record(PLUGIN_VM, owner_tag="xcpng-xo"),
            "vm-prod": vm_record("production-db"),
        }
    )
    assert reaper.main() == 0
    assert fake.destroyed == [
        "vm-xo-leaked"
    ], "the reaper cannot see a VM an XO cloud leaked"


def test_cloud_filter_matches_the_xo_tag_and_spares_other_clouds(pool):
    """--cloud reads either marker, and a tag for another cloud is still another cloud's."""
    fake = pool(
        {
            "vm-xo": vm_record("xcpng-a-1111", owner_tag="xcpng-xo"),
            "vm-xapi": vm_record("xcpng-b-2222", owner="xcpng-xo"),
            "vm-other": vm_record("xcpng-c-3333", owner_tag="xcpng-lab"),
        },
        argv=("reaper.py", "--apply", "--include-live", "--cloud", "xcpng-xo"),
    )
    assert reaper.main() == 0
    assert sorted(fake.destroyed) == ["vm-xapi", "vm-xo"]


@pytest.mark.parametrize("flag", ["snapshot", "template", "control_domain"])
def test_each_guard_also_spares_a_tagged_vm(pool, flag):
    """Whether XAPI copies tags onto a snapshot is not measured here. If it does, the tag
    alone would condemn a restore point, so the flags have to spare it either way."""
    fake = pool({"vm-x": vm_record(PLUGIN_VM, owner_tag="xcpng-xo", **{flag: True})})
    assert reaper.main() == 0
    assert fake.destroyed == [], f"the {flag} guard did not spare a tagged VM"


def test_snapshots_templates_and_the_control_domain_are_spared(pool):
    """A snapshot is a VM object, inherits the marker from the VM it was taken of, and reports
    Halted like a dead agent. Destroying one takes the operator's restore point with it.

    Every spared record here carries the marker on purpose. A snapshot of a marked agent really
    does inherit other_config, so the marker alone cannot save it and these guards stay
    load-bearing exactly as they were under the prefix.
    """
    fake = pool(
        {
            "vm-agent": vm_record(PLUGIN_VM, owner=CLOUD),
            "vm-snap": vm_record(f"{PLUGIN_VM}-preupgrade", owner=CLOUD, snapshot=True),
            "vm-template": vm_record(
                "xcpng-golden-template", owner=CLOUD, template=True
            ),
            "vm-dom0": vm_record(
                "xcpng-control-domain", owner=CLOUD, control_domain=True
            ),
            "vm-prod": vm_record("production-db"),
        }
    )
    assert reaper.main() == 0
    assert fake.destroyed == ["vm-agent"]


@pytest.mark.parametrize("flag", ["snapshot", "template", "control_domain"])
def test_each_guard_is_load_bearing_on_a_marked_vm(pool, flag):
    """Each flag alone must spare a VM that carries the marker."""
    fake = pool({"vm-x": vm_record(PLUGIN_VM, owner=CLOUD, **{flag: True})})
    assert reaper.main() == 0
    assert fake.destroyed == [], f"the {flag} guard did not spare a marked VM"


def test_a_stuck_vm_does_not_abandon_the_rest_of_the_sweep(pool, capsys):
    """The safety net must not fail open on the one occasion it is needed."""
    fake = pool(
        {
            "vm-stuck": vm_record("xcpng-agent-1111", owner=CLOUD),
            "vm-ok": vm_record("xcpng-agent-3333", owner=CLOUD),
        },
        stuck=["vm-stuck"],
    )
    rc = reaper.main()

    assert "vm-ok" in fake.destroyed, "the sweep stopped at the stuck VM"
    assert "vm-stuck" not in fake.destroyed
    assert rc == 1, "a VM it could not reap must be a non-zero exit"
    assert "not reaped" in capsys.readouterr().err


def test_orphaned_vdis_are_reported_as_failure(pool):
    """The VDI count rising across a reap means teardown leaked. That is the headline claim."""
    pool({"vm-1": vm_record(PLUGIN_VM, owner=CLOUD)}, vdis_after=9)
    assert reaper.main() == 1


def test_dry_run_destroys_nothing(pool):
    fake = pool({"vm-1": vm_record(PLUGIN_VM, owner=CLOUD)}, argv=("reaper.py",))
    assert reaper.main() == 0
    assert fake.destroyed == []


# ---- Legacy prefix mode: opt-in, and guarded ----


def test_prefix_mode_still_reaps_the_pre_plugin_probe_vms(pool):
    """measure_clone.py's VMs predate the marker, so the escape hatch has to keep working."""
    fake = pool(
        {
            "vm-probe": vm_record("jenkins-ci-probe-1"),
            "vm-prod": vm_record("production-db"),
        },
        argv=("reaper.py", "--apply", "--prefix", "jenkins-ci-", "--force"),
    )
    assert reaper.main() == 0
    assert fake.destroyed == ["vm-probe"]


def test_apply_with_empty_prefix_is_refused_before_the_pool_is_contacted(monkeypatch):
    """`"anything".startswith("")` is true, so an empty prefix matches every VM on the pool."""
    monkeypatch.setattr(reaper.sys, "argv", ["reaper.py", "--apply", "--prefix", ""])

    def explode(*args, **kwargs):
        raise AssertionError("connected to the pool despite an empty prefix")

    monkeypatch.setattr(reaper, "Xapi", explode)

    with pytest.raises(SystemExit) as caught:
        reaper.main()
    assert caught.value.code == 2


@pytest.mark.parametrize("cloud", ["", " ", "\t"])
@pytest.mark.parametrize("apply", [False, True])
def test_an_empty_cloud_is_refused_before_the_pool_is_contacted(monkeypatch, cloud, apply):
    """`if args.cloud` reads an empty name as no filter, so --cloud='' would select every cloud's VMs."""
    argv = ["reaper.py", f"--cloud={cloud}"] + (["--apply", "--include-live"] if apply else [])
    monkeypatch.setattr(reaper.sys, "argv", argv)

    def explode(*args, **kwargs):
        raise AssertionError("connected to the pool despite an empty --cloud")

    monkeypatch.setattr(reaper, "Xapi", explode)

    with pytest.raises(SystemExit) as caught:
        reaper.main()
    assert caught.value.code == 2


def test_a_named_cloud_still_filters(pool):
    """Control for the test above: a real name passes the check and the run reaches the pool."""
    fake = pool(
        {"vm-1": vm_record("anything")},
        argv=("reaper.py", "--cloud=xcpng"),
    )
    assert reaper.main() == 0
    assert fake.destroyed == []


def test_empty_prefix_without_apply_is_allowed(pool):
    """A dry run destroys nothing, so an empty prefix is harmless and useful for listing."""
    fake = pool(
        {"vm-1": vm_record("production-db")}, argv=("reaper.py", "--prefix", "")
    )
    assert reaper.main() == 0
    assert fake.destroyed == []


def test_a_short_prefix_apply_is_refused_without_force(monkeypatch):
    """`--apply --prefix jenkins-` destroys jenkins-golden-debian and its disk.

    docs/golden-image.md already documents that exact footgun, and the image is not
    recoverable without a rebuild. Refuse before the pool is contacted.
    """
    monkeypatch.setattr(
        reaper.sys, "argv", ["reaper.py", "--apply", "--prefix", "jenkins-"]
    )

    def explode(*args, **kwargs):
        raise AssertionError(
            "connected to the pool despite a golden-image-matching prefix"
        )

    monkeypatch.setattr(reaper, "Xapi", explode)

    with pytest.raises(SystemExit) as caught:
        reaper.main()
    assert caught.value.code == 2


def test_a_non_interactive_prefix_apply_destroys_nothing_without_force(pool, capsys):
    """No TTY means nobody to confirm to. Fail closed rather than sweep by name unattended."""
    fake = pool(
        {"vm-probe": vm_record("jenkins-ci-probe-1")},
        argv=("reaper.py", "--apply", "--prefix", "jenkins-ci-"),
    )
    assert reaper.main() == 2
    assert fake.destroyed == []
    assert "without --force" in capsys.readouterr().err


def test_a_detached_stdin_prefix_apply_destroys_nothing(pool, capsys, monkeypatch):
    """sys.stdin is None, not merely closed, when the interpreter runs with stdin detached.

    That is still nobody to confirm to, so it must take the same refusal as a non-TTY rather than
    raise AttributeError out of the confirmation prompt. Both outcomes destroy nothing, but one of
    them prints the reason.
    """
    fake = pool(
        {"vm-probe": vm_record("jenkins-ci-probe-1")},
        argv=("reaper.py", "--apply", "--prefix", "jenkins-ci-"),
    )
    monkeypatch.setattr(reaper.sys, "stdin", None)

    assert reaper.main() == 2
    assert fake.destroyed == []
    assert "without --force" in capsys.readouterr().err


def test_a_record_with_a_null_other_config_is_not_a_crash(pool):
    """Defensive: a record whose other_config is None must read as unmarked, not raise.

    I could not get real XAPI to emit this (it types other_config as a map and returns {} when
    empty), so this pins the guard rather than a reproduced failure.
    """
    records = {
        "vm-odd": vm_record("xcpng-weird-1"),
        "vm-ok": vm_record(PLUGIN_VM, owner=CLOUD),
    }
    records["vm-odd"]["other_config"] = None
    fake = pool(records)

    assert reaper.main() == 0
    assert fake.destroyed == [
        "vm-ok"
    ], "a null other_config must read as unmarked, not match or explode"


def test_prefix_and_cloud_together_are_refused(monkeypatch):
    """--cloud filters the marker, so combining it with a name prefix asks for two things at once."""
    monkeypatch.setattr(
        reaper.sys, "argv", ["reaper.py", "--prefix", "jenkins-ci-", "--cloud", CLOUD]
    )
    with pytest.raises(SystemExit) as caught:
        reaper.main()
    assert caught.value.code == 2


# ---- the disk count is taken on the SRs the reaped disks are on (#318) ----


def test_a_leak_on_another_sr_than_the_default_is_reported(pool, capsys):
    """The lab has a local SR per host. The default SR stays flat; the leak is on the other one."""
    pool(
        {"vm-1": vm_record(PLUGIN_VM, owner=CLOUD)},
        disk_srs={"vm-1": "OpaqueRef:sr-b"},
        sr_counts={"OpaqueRef:sr": (5, 5), "OpaqueRef:sr-b": (3, 4)},
    )
    assert reaper.main() == 1
    err = capsys.readouterr().err
    assert "Disks were orphaned" in err and "OpaqueRef:sr-b" in err


def test_only_the_srs_holding_the_doomed_disks_are_measured(pool):
    fake = pool(
        {"vm-1": vm_record(PLUGIN_VM, owner=CLOUD)},
        disk_srs={"vm-1": "OpaqueRef:sr-b"},
        sr_counts={"OpaqueRef:sr": (5, 9), "OpaqueRef:sr-b": (3, 3)},
    )
    assert reaper.main() == 0, "a count rising on an SR the reap never touched is not this reap's leak"
    assert {e for e in fake.events if e.startswith("count:")} == {"count:OpaqueRef:sr-b"}


def test_the_count_before_is_taken_before_anything_is_destroyed(pool):
    fake = pool({"vm-1": vm_record(PLUGIN_VM, owner=CLOUD)})
    reaper.main()
    assert fake.events.index("count:OpaqueRef:sr") < fake.events.index("destroy:vm-1")


# ---- dom0 cross-check: XAPI's power_state can lie (#48) ----
#
# The reap gates VM.hard_shutdown on power_state; a VM that falsely reads Halted skips the
# shutdown and has its disk destroyed under a live domain. --dom0-check reads `xl list` straight
# from dom0 and refuses that exact pair. The integration tests stub live_domains_on_dom0 so no ssh
# is attempted; the unit tests at the bottom cover the ssh helper itself.


def _stub_dom0(monkeypatch, live=(), raises=None):
    """Replace the dom0 ssh call with a canned answer (or failure). No network."""

    def fake(*args, **kwargs):
        if raises is not None:
            raise raises
        return set(live)

    monkeypatch.setattr(reaper, "live_domains_on_dom0", fake)


@pytest.mark.parametrize("identifier", ["uuid", "name_label"])
def test_dom0_check_refuses_a_halted_vm_live_on_dom0(
    pool, monkeypatch, capsys, identifier
):
    """The lie: XAPI reads Halted, dom0 has a live domain. Refuse it, do not destroy its disk.

    dom0 names its domains by uuid on XCP-ng, but the match falls back to name_label so the check
    does not depend on that; both identifiers must condemn the VM.
    """
    rec = vm_record(PLUGIN_VM, owner=CLOUD, power="Halted")
    fake = pool(
        {"vm-lie": rec}, argv=("reaper.py", "--apply", "--include-live", "--dom0-check")
    )
    _stub_dom0(monkeypatch, live=[rec[identifier]])

    assert reaper.main() == 1, "a refused VM must be a non-zero exit"
    assert fake.destroyed == [], "destroyed a VM dom0 still had a live domain for"
    err = capsys.readouterr().err
    assert "REFUSING" in err and "dom0 has a live domain" in err


def test_dom0_check_allows_a_halted_vm_absent_from_dom0(pool, monkeypatch):
    """A genuinely halted VM is absent from `xl list`, so the check clears it and it reaps."""
    fake = pool(
        {"vm-dead": vm_record(PLUGIN_VM, owner=CLOUD, power="Halted")},
        argv=("reaper.py", "--apply", "--include-live", "--dom0-check"),
    )
    _stub_dom0(monkeypatch, live=["Domain-0"])  # dom0 has no domain for this VM

    assert reaper.main() == 0
    assert fake.destroyed == ["vm-dead"]


def test_dom0_check_still_reaps_a_running_leaked_agent(pool, monkeypatch):
    """A leaked *running* agent (XAPI Running, dom0 live) is consistent, not the lie.

    The reaper must still tear it down: destroy_with_disks hard_shuts it down correctly because the
    record it acts on is true. Refusing here would break the tool's own job.
    """
    rec = vm_record(PLUGIN_VM, owner=CLOUD, power="Running")
    fake = pool(
        {"vm-run": rec}, argv=("reaper.py", "--apply", "--include-live", "--dom0-check")
    )
    _stub_dom0(monkeypatch, live=[rec["uuid"]])

    assert reaper.main() == 0
    assert fake.destroyed == ["vm-run"], "a running leaked agent must still be reapable"


def test_dom0_check_fails_closed_when_dom0_is_unreachable(pool, monkeypatch):
    """If the second opinion cannot be had, destroy nothing. A raise beats sweeping blind.

    The CLI wrapper turns this XapiError into exit 2; here it propagates, and crucially the raise
    happens before the destroy loop, so nothing is torn down.
    """
    fake = pool(
        {"vm-x": vm_record(PLUGIN_VM, owner=CLOUD, power="Halted")},
        argv=("reaper.py", "--apply", "--include-live", "--dom0-check"),
    )
    _stub_dom0(monkeypatch, raises=XapiError("DOM0_UNREACHABLE", "no route"))

    with pytest.raises(XapiError):
        reaper.main()
    assert fake.destroyed == [], "a VM was destroyed despite an unverifiable dom0"


def test_dom0_check_flags_the_lie_in_a_dry_run(pool, monkeypatch, capsys):
    """A dry run destroys nothing anyway, but the flag still surfaces the desync and exits 1."""
    rec = vm_record(PLUGIN_VM, owner=CLOUD, power="Halted")
    fake = pool({"vm-lie": rec}, argv=("reaper.py", "--dom0-check"))
    _stub_dom0(monkeypatch, live=[rec["uuid"]])

    assert reaper.main() == 1
    assert fake.destroyed == []
    assert "REFUSING" in capsys.readouterr().err


def test_without_the_flag_dom0_is_never_contacted(pool, monkeypatch):
    """The check is opt-in. A default run must not try to ssh anywhere."""

    def explode(*args, **kwargs):
        raise AssertionError("contacted dom0 without --dom0-check")

    monkeypatch.setattr(reaper, "live_domains_on_dom0", explode)
    fake = pool({"vm-1": vm_record(PLUGIN_VM, owner=CLOUD, power="Halted")})

    assert reaper.main() == 0
    assert fake.destroyed == ["vm-1"]


# ---- the ssh helper itself (#317) ----

XL = (
    "Name                                    ID   Mem VCPUs\tState\tTime(s)\n"
    "Domain-0                                 0  2048     6     r-----   1234.5\n"
    "244561b4-1fdf-6739-6fec-006defa76152    18  2048     2     -b----     12.3\n"
)


class _Ssh:
    """Stands in for subprocess.run: answers each host from a script, and records every call."""

    def __init__(self, answers):
        self.answers = answers
        self.calls = []

    def __call__(self, argv, **kwargs):
        self.calls.append((argv, kwargs))
        host = next(a.split("@", 1)[1] for a in argv if a.startswith("root@"))
        mode = "password" if argv[0] == "sshpass" else "key"
        answer = self.answers[(host, mode)]
        if isinstance(answer, str) and answer.startswith("ERR:"):
            raise reaper.subprocess.CalledProcessError(255, argv, stderr=answer[4:])
        return types.SimpleNamespace(stdout=answer)


def _install(monkeypatch, answers, sshpass="/usr/bin/sshpass"):
    ssh = _Ssh(answers)
    monkeypatch.setattr(reaper.subprocess, "run", ssh)
    monkeypatch.setattr(reaper.shutil, "which", lambda _: sshpass)
    return ssh


def test_live_domains_parses_xl_list(monkeypatch):
    """Every `xl list` row past the header contributes its first column as a live domain name."""
    _install(monkeypatch, {("h1", "key"): XL})
    assert reaper.live_domains_on_dom0(["h1"], "pw") == {
        "Domain-0",
        "244561b4-1fdf-6739-6fec-006defa76152",
    }


def test_every_call_checks_the_host_key(monkeypatch):
    """The password goes to root on dom0. With checking off, whatever answered port 22 got it."""
    ssh = _install(monkeypatch, {("h1", "key"): "ERR:Permission denied (publickey).", ("h1", "password"): XL})
    reaper.live_domains_on_dom0(["h1"], "pw")
    assert len(ssh.calls) == 2, "the fixture must exercise both the key and the password call"
    for argv, _kwargs in ssh.calls:
        assert "StrictHostKeyChecking=yes" in argv, argv
        assert "StrictHostKeyChecking=no" not in argv and "UserKnownHostsFile=/dev/null" not in argv, argv


def test_the_key_is_tried_first_and_the_password_is_not_sent(monkeypatch):
    ssh = _install(monkeypatch, {("h1", "key"): XL})
    reaper.live_domains_on_dom0(["h1"], "pw")
    [(argv, kwargs)] = ssh.calls
    assert argv[0] == "ssh" and "BatchMode=yes" in argv
    assert "SSHPASS" not in (kwargs.get("env") or {}), "no password in the key attempt's environment"


def test_the_password_follows_only_a_refused_key(monkeypatch):
    ssh = _install(monkeypatch, {("h1", "key"): "ERR:Permission denied (publickey).", ("h1", "password"): XL})
    assert "Domain-0" in reaper.live_domains_on_dom0(["h1"], "pw")
    argv, kwargs = ssh.calls[1]
    assert argv[:2] == ["sshpass", "-e"] and kwargs["env"]["SSHPASS"] == "pw"


def test_too_many_offered_keys_is_a_refusal_too(monkeypatch):
    """What the lab pool answered an ssh agent holding many keys, with no --dom0-identity given."""
    ssh = _install(
        monkeypatch,
        {
            ("h1", "key"): "ERR:Received disconnect from h1 port 22:2: Too many authentication failures",
            ("h1", "password"): XL,
        },
    )
    assert "Domain-0" in reaper.live_domains_on_dom0(["h1"], "pw")
    assert [argv[0] for argv, _ in ssh.calls] == ["ssh", "sshpass"]


def test_an_unknown_host_key_never_gets_the_password(monkeypatch):
    """The case #317 is about: a host that is not the one known_hosts names gets nothing."""
    ssh = _install(monkeypatch, {("h1", "key"): "ERR:Host key verification failed."})
    with pytest.raises(XapiError) as caught:
        reaper.live_domains_on_dom0(["h1"], "pw")
    assert caught.value.message == "DOM0_UNREACHABLE"
    assert "known_hosts" in str(caught.value)
    assert [argv[0] for argv, _ in ssh.calls] == ["ssh"], "no password attempt after a host key failure"


def test_no_password_means_no_fallback(monkeypatch):
    ssh = _install(monkeypatch, {("h1", "key"): "ERR:Permission denied (publickey)."})
    with pytest.raises(XapiError) as caught:
        reaper.live_domains_on_dom0(["h1"], "")
    assert caught.value.message == "DOM0_UNREACHABLE"
    assert len(ssh.calls) == 1


def test_the_password_fallback_needs_sshpass(monkeypatch):
    """No sshpass means the fallback cannot run; say so rather than pretend dom0 is clean."""
    _install(monkeypatch, {("h1", "key"): "ERR:Permission denied (publickey)."}, sshpass=None)
    with pytest.raises(XapiError) as caught:
        reaper.live_domains_on_dom0(["h1"], "pw")
    assert caught.value.message == "DOM0_CHECK_UNAVAILABLE"


def test_a_key_that_works_needs_no_sshpass(monkeypatch):
    _install(monkeypatch, {("h1", "key"): XL}, sshpass=None)
    assert "Domain-0" in reaper.live_domains_on_dom0(["h1"], "pw")


def test_every_host_is_read_and_one_unreadable_host_fails_the_check(monkeypatch):
    """A VM's domain runs on the host it is resident on, so each host's dom0 is read."""
    other = "Name ID\nvm-on-h2 3 1024 1 -b---- 1.0\n"
    _install(monkeypatch, {("h1", "key"): XL, ("h2", "key"): other})
    live = reaper.live_domains_on_dom0(["h1", "h2"], "pw")
    assert "vm-on-h2" in live and "Domain-0" in live

    _install(monkeypatch, {("h1", "key"): XL, ("h2", "key"): "ERR:Connection timed out"})
    with pytest.raises(XapiError):
        reaper.live_domains_on_dom0(["h1", "h2"], "pw")


def test_an_identity_is_used_alone(monkeypatch):
    ssh = _install(monkeypatch, {("h1", "key"): XL})
    reaper.live_domains_on_dom0(["h1"], "pw", identity="/k/id")
    argv, _ = ssh.calls[0]
    assert argv[argv.index("-i") + 1] == "/k/id" and "IdentitiesOnly=yes" in argv


def test_a_pool_with_no_hosts_fails_closed():
    class NoHosts:
        def call(self, method):
            return {}

    with pytest.raises(XapiError):
        reaper.pool_host_addresses(NoHosts())


def test_the_check_reads_every_pool_host(pool, monkeypatch):
    """End to end: the sweep hands the check every host's address, not only the connected one."""
    seen = {}

    def fake(hosts, password, identity=None):
        seen["hosts"] = hosts
        return set()

    monkeypatch.setattr(reaper, "live_domains_on_dom0", fake)
    fake_pool = pool(
        {"vm-1": vm_record(PLUGIN_VM, owner=CLOUD, power="Halted")},
        argv=("reaper.py", "--apply", "--include-live", "--dom0-check"),
    )
    fake_pool.hosts = {"OpaqueRef:a": {"address": "10.0.0.2"}, "OpaqueRef:b": {"address": "10.0.0.1"}}
    assert reaper.main() == 0
    assert seen["hosts"] == ["10.0.0.1", "10.0.0.2"]


# --- #246: an operator's hand-made clone inherits the marker and must survive ---------------


@pytest.mark.parametrize("backend", ["owner", "owner_tag"])
def test_a_hand_made_clone_of_an_agent_survives_while_the_agent_is_reaped(
    pool, backend
):
    """The sweep end to end, both backends, both outcomes in one run.

    `vm-agent` is a clone the plugin made and lost. `vm-copy` is what an operator gets by
    cloning it to investigate a failing build, and `VM.clone` copies other_config and tags
    alike, so it carries the same marker. Before #246 a default --apply destroyed both and
    reported both as plugin clones.

    Both assertions matter and neither alone would do. Dropping the first would pass against
    a check that refuses everything, which strands every leaked disk the tool exists for;
    dropping the second is the bug.
    """
    fake = pool(
        {
            "vm-agent": vm_record(PLUGIN_VM, **{backend: CLOUD}),
            "vm-copy": vm_record(
                "investigating-a-failure", inherited_from=PLUGIN_VM, **{backend: CLOUD}
            ),
        }
    )
    assert reaper.main() == 0
    assert fake.destroyed == [
        "vm-agent"
    ], "an operator's clone was destroyed with its disks"


def test_the_cloud_filter_does_not_reach_an_inherited_marker_either(pool):
    """--cloud narrows the sweep; it must not widen what counts as ownership."""
    fake = pool(
        {"vm-copy": vm_record("copy", owner=CLOUD, inherited_from=PLUGIN_VM)},
        argv=("reaper.py", "--apply", "--include-live", "--cloud", CLOUD),
    )
    assert reaper.main() == 0
    assert fake.destroyed == []


def test_a_skipped_clone_is_reported_rather_than_passed_over(pool, capsys):
    """A marked VM absent from the list, with no word about why, reads as the sweep missing
    it -- and the next thing reached for is --prefix, which has none of these guards."""
    pool(
        {
            "vm-copy": vm_record(
                "investigating-a-failure", owner=CLOUD, inherited_from=PLUGIN_VM
            )
        },
        argv=("reaper.py",),
    )
    reaper.main()
    out = capsys.readouterr().out
    assert "SKIPPING 'investigating-a-failure'" in out
    assert "inherited" in out
    assert (
        CLOUD in out
    ), "the operator needs the cloud name to know whose marker it carries"


def test_a_clone_stamped_before_the_uuid_check_is_still_reaped(pool):
    """The grace path at the sweep level. These are real leaks made by an older plugin, and
    refusing them would strand exactly the disks this tool exists to reclaim."""
    fake = pool({"vm-old": vm_record(PLUGIN_VM, owner=CLOUD, stamped=False)})
    assert reaper.main() == 0
    assert fake.destroyed == ["vm-old"]


def test_prefix_mode_reports_no_skips_because_it_reads_no_marker(pool, capsys):
    """Prefix mode selects on a name and knows nothing about ownership. Printing a SKIPPING
    line there would claim a check that run did not make.

    The VM is named so the prefix does NOT match it. A name that matched would be selected
    before the skip branch is ever reached, so the test would pass against a reaper that
    reports skips in every mode -- which is what the first version of it did.
    """
    pool(
        {
            "vm-copy": vm_record(
                "investigating-a-failure", owner=CLOUD, inherited_from=PLUGIN_VM
            )
        },
        argv=("reaper.py", "--prefix", "jenkins-ci-"),
    )
    reaper.main()
    assert "SKIPPING" not in capsys.readouterr().out


def test_the_skip_notice_is_narrowed_by_cloud_like_the_sweep_itself(pool, capsys):
    """An operator asking about one cloud has no use for a notice about another's inherited
    marker, and a notice nobody needs is how a useful one stops being read.

    The VM here carries a marker for a cloud the run did not ask about, so a reaper that
    reported every inherited marker regardless would still print a SKIPPING line for it.
    """
    pool(
        {
            "vm-copy": vm_record(
                "someone-elses", owner="xcpng-other", inherited_from=PLUGIN_VM
            )
        },
        argv=("reaper.py", "--cloud", CLOUD),
    )
    reaper.main()
    assert "SKIPPING" not in capsys.readouterr().out


# --- #250: a record carrying two clouds' markers must not be reaped by --cloud --------------


def _two_cloud_record(name, mine, theirs):
    """A clone cloud `mine` made from a template descended from cloud `theirs`' agent.

    XO tags are a set and the plugin's PUT adds to it, so the clone keeps the inherited marker
    and stamp and gains its own. Its uuid is among the stamps, so the #246 check passes and
    only the count of markers distinguishes it.
    """
    rec = vm_record(name)
    rec["tags"] = [
        f"xcpng-cloud:{theirs}",
        "xcpng-cloud-uuid:uuid-their-agent",
        f"xcpng-cloud:{mine}",
        f"xcpng-cloud-uuid:uuid-{name}",
    ]
    return rec


def test_cloud_filter_does_not_reap_a_vm_carrying_another_clouds_marker(pool):
    """The #250 defect end to end. Before the fix this run destroyed the VM with its disks."""
    fake = pool(
        {"vm-b": _two_cloud_record("b-agent", mine=CLOUD, theirs="xcpng-other")},
        argv=("reaper.py", "--apply", "--include-live", "--cloud", "xcpng-other"),
    )
    assert reaper.main() == 0
    assert fake.destroyed == [], "a VM another cloud provisioned was destroyed"


def test_an_unnarrowed_sweep_still_reaps_it(pool):
    """The other half, and the one that stops this being a blanket refusal: the VM is still
    the plugin's, so a sweep that names no cloud must still reclaim its disks."""
    fake = pool(
        {"vm-b": _two_cloud_record("b-agent", mine=CLOUD, theirs="xcpng-other")}
    )
    assert reaper.main() == 0
    assert fake.destroyed == ["vm-b"]


def test_the_ambiguous_skip_is_reported_with_both_cloud_names(pool, capsys):
    """Silence here sends the operator to --prefix, which has none of these guards."""
    pool(
        {"vm-b": _two_cloud_record("b-agent", mine=CLOUD, theirs="xcpng-other")},
        argv=("reaper.py", "--cloud", CLOUD),
    )
    reaper.main()
    out = capsys.readouterr().out
    assert "SKIPPING 'b-agent'" in out
    assert "more than one" in out
    assert CLOUD in out and "xcpng-other" in out
    # The advice has to be safe as well as present. Marker mode selects every marked VM and
    # never prompts, so telling an operator to "just drop --cloud" is how this skip notice
    # turns into a pool-wide destroy. Found in review of the first version of this message.
    assert "every marked VM" in out and "does not confirm" in out
    assert "by hand" in out
    # It must not claim a stamp count: the record carries two, and only the match is singular.
    assert "one uuid stamp" not in out


def test_a_single_marker_vm_is_still_reaped_by_its_cloud(pool):
    """Control. A guard that fired on every record would pass the tests above and break the
    tool, which is exactly the failure mode the #246 mutations were written against."""
    fake = pool(
        {"vm-a": vm_record(PLUGIN_VM, owner_tag=CLOUD)},
        argv=("reaper.py", "--apply", "--include-live", "--cloud", CLOUD),
    )
    assert reaper.main() == 0
    assert fake.destroyed == ["vm-a"]


# --- #316: a live agent is not a leak ---------------------------------------------------------
#
# The marker says the plugin made a VM. It does not say the plugin has lost it: every agent mid-build
# and every warm spare carries the same marker. Only the controller knows which ones it still uses, so
# a marker-mode --apply has to be told, either with the controller's node list or by the operator
# stating there is nothing live to keep.

LIVE = "xcpng-jenkins-golden-debian-1111aaaa"
LOST = "xcpng-jenkins-golden-debian-2222bbbb"


def _two_agents():
    return {
        "vm-live": vm_record(LIVE, owner=CLOUD, power="Running"),
        "vm-lost": vm_record(LOST, owner=CLOUD, power="Running"),
    }


def test_a_marker_apply_without_a_node_list_is_refused_before_the_pool_is_contacted(
    monkeypatch,
):
    """The issue itself: plain --apply would destroy the live agent along with the lost one."""
    monkeypatch.setattr(
        reaper, "Xapi", lambda *a, **k: pytest.fail("the pool was contacted")
    )
    monkeypatch.setattr(reaper.sys, "argv", ["reaper.py", "--apply"])
    with pytest.raises(SystemExit) as exc:
        reaper.main()
    assert exc.value.code == 2


def test_a_dry_run_needs_no_node_list(pool):
    """Looking is always allowed; the banners in the plugin print a dry-run command."""
    fake = pool(_two_agents(), argv=("reaper.py",))
    assert reaper.main() == 0
    assert fake.destroyed == []


def test_a_node_the_controller_still_has_is_kept(pool, tmp_path, capsys):
    nodes = tmp_path / "nodes.txt"
    nodes.write_text(f"# from the controller\n{LIVE}\n\n")
    fake = pool(
        _two_agents(), argv=("reaper.py", "--apply", "--keep-nodes", str(nodes))
    )
    assert reaper.main() == 0
    assert fake.destroyed == ["vm-lost"], "a live agent was destroyed"
    assert f"KEEPING {LIVE!r}" in capsys.readouterr().out


def test_the_node_list_can_be_the_controllers_computer_json(pool, tmp_path):
    """What `curl .../computer/api/json?tree=computer[displayName]` returns, piped in unedited."""
    nodes = tmp_path / "computer.json"
    nodes.write_text(
        '{"_class":"hudson.model.ComputerSet","computer":['
        '{"_class":"hudson.model.Hudson$MasterComputer","displayName":"Built-In Node"},'
        f'{{"_class":"io.jenkins.plugins.xcpng.XcpngComputer","displayName":"{LIVE}"}}]}}'
    )
    fake = pool(
        _two_agents(), argv=("reaper.py", "--apply", "--keep-nodes", str(nodes))
    )
    assert reaper.main() == 0
    assert fake.destroyed == ["vm-lost"]


@pytest.mark.parametrize(
    "entry",
    [
        '{"_class":"io.jenkins.plugins.xcpng.XcpngComputer"}',
        '{"_class":"io.jenkins.plugins.xcpng.XcpngComputer","displayName":null}',
        '"not-a-computer"',
    ],
)
def test_a_computer_json_entry_without_a_name_refuses_the_whole_list(
    pool, tmp_path, entry
):
    """Dropping the entry would leave a shorter list that still passes the empty check, and the agent it
    stood for would be reaped. A list that cannot be read in full is not a list of what is live.
    """
    nodes = tmp_path / "computer.json"
    nodes.write_text('{"computer":[{"displayName":"Built-In Node"},' + entry + "]}")
    fake = pool(
        _two_agents(), argv=("reaper.py", "--apply", "--keep-nodes", str(nodes))
    )
    with pytest.raises(SystemExit) as exc:
        reaper.main()
    assert exc.value.code == 2
    assert fake.destroyed == []


def _aged(path, minutes):
    """Backdate a file's modification time, as a list saved earlier and reused would be."""
    import os
    import time

    then = time.time() - minutes * 60
    os.utime(path, (then, then))
    return path


def test_a_stale_node_list_file_is_refused_before_the_pool_is_contacted(
    monkeypatch, tmp_path
):
    """A saved list does not know about agents provisioned since. Reused an hour later, every one of
    them reads as a leak."""
    nodes = tmp_path / "nodes.txt"
    nodes.write_text(f"{LIVE}\n")
    _aged(nodes, 6)
    monkeypatch.setattr(
        reaper, "Xapi", lambda *a, **k: pytest.fail("the pool was contacted")
    )
    monkeypatch.setattr(
        reaper.sys, "argv", ["reaper.py", "--apply", "--keep-nodes", str(nodes)]
    )
    with pytest.raises(SystemExit) as exc:
        reaper.main()
    assert exc.value.code == 2


def test_an_older_node_list_is_accepted_when_the_operator_raises_the_limit(
    pool, tmp_path
):
    nodes = tmp_path / "nodes.txt"
    nodes.write_text(f"{LIVE}\n")
    _aged(nodes, 6)
    fake = pool(
        _two_agents(),
        argv=(
            "reaper.py",
            "--apply",
            "--keep-nodes",
            str(nodes),
            "--keep-nodes-max-age",
            "10",
        ),
    )
    assert reaper.main() == 0
    assert fake.destroyed == ["vm-lost"]


def test_a_stale_node_list_does_not_stop_a_dry_run(pool, tmp_path):
    """A dry run destroys nothing, so an old list costs nothing there."""
    nodes = tmp_path / "nodes.txt"
    nodes.write_text(f"{LIVE}\n")
    _aged(nodes, 60)
    fake = pool(_two_agents(), argv=("reaper.py", "--keep-nodes", str(nodes)))
    assert reaper.main() == 0
    assert fake.destroyed == []


def test_the_node_list_can_come_from_stdin(pool, monkeypatch):
    import io

    monkeypatch.setattr(reaper.sys, "stdin", io.StringIO(f"{LIVE}\n"))
    fake = pool(_two_agents(), argv=("reaper.py", "--apply", "--keep-nodes", "-"))
    assert reaper.main() == 0
    assert fake.destroyed == ["vm-lost"]


def test_an_empty_node_list_is_refused(pool, tmp_path):
    """An empty file is what a failed curl leaves behind. Reading it as "nothing is live" is the bug again."""
    nodes = tmp_path / "nodes.txt"
    nodes.write_text("\n# nothing\n")
    fake = pool(
        _two_agents(), argv=("reaper.py", "--apply", "--keep-nodes", str(nodes))
    )
    with pytest.raises(SystemExit) as exc:
        reaper.main()
    assert exc.value.code == 2
    assert fake.destroyed == []


def test_include_live_reaps_everything_the_marker_selects(pool):
    """The controller is gone, or every agent is meant to go: the operator says so explicitly."""
    fake = pool(_two_agents(), argv=("reaper.py", "--apply", "--include-live"))
    assert reaper.main() == 0
    assert sorted(fake.destroyed) == ["vm-live", "vm-lost"]


def test_keep_nodes_and_include_live_together_are_refused(monkeypatch, tmp_path):
    nodes = tmp_path / "nodes.txt"
    nodes.write_text(f"{LIVE}\n")
    monkeypatch.setattr(
        reaper, "Xapi", lambda *a, **k: pytest.fail("the pool was contacted")
    )
    monkeypatch.setattr(
        reaper.sys,
        "argv",
        ["reaper.py", "--apply", "--include-live", "--keep-nodes", str(nodes)],
    )
    with pytest.raises(SystemExit):
        reaper.main()


def test_a_kept_node_is_reported_in_a_dry_run_too(pool, tmp_path, capsys):
    nodes = tmp_path / "nodes.txt"
    nodes.write_text(f"{LIVE}\n")
    fake = pool(_two_agents(), argv=("reaper.py", "--keep-nodes", str(nodes)))
    assert reaper.main() == 0
    out = capsys.readouterr().out
    assert f"KEEPING {LIVE!r}" in out
    assert "matching VMs carrying the 'xcpng-cloud' marker: 1 VM(s)" in out
    assert fake.destroyed == []


@pytest.mark.parametrize(
    "page",
    [
        "<!DOCTYPE html>\n<html><head><title>Authentication required</title></head>\n"
        "<body>\nYou are authenticated as: anonymous\n</body></html>\n",
        "  <html>\n<body>Error 403 No valid crumb</body></html>",
    ],
)
def test_an_html_error_page_is_refused_not_read_as_node_names(pool, tmp_path, page):
    """curl -s without -f passes a failed login's error page through. Read as names, it is a non-empty
    list that matches no VM, so every live agent would be reaped while the empty-list guard stays quiet.
    """
    nodes = tmp_path / "nodes.txt"
    nodes.write_text(page)
    fake = pool(
        _two_agents(), argv=("reaper.py", "--apply", "--keep-nodes", str(nodes))
    )
    with pytest.raises(SystemExit) as exc:
        reaper.main()
    assert exc.value.code == 2
    assert fake.destroyed == []
