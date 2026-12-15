package com.qiheng.erp.ai.capability.python;

/**
 * 分析沙箱的专用身份、目录布局和固定脚本。
 *
 * <p>分析代码以固定低权限用户运行，与容器内 nginx worker（nobody/65534）区分；
 * 清理脚本只处理该 UID 在容器内产生的进程和可写文件，不触碰沙箱服务自身。</p>
 */
final class AnalysisSandboxLayout {
    /** 分析代码专用 UID；镜像构建时需确认未被占用。 */
    static final int ANALYSIS_UID = 64100;
    /** 分析代码专用 GID。 */
    static final int ANALYSIS_GID = 64100;
    static final String ROOT = "/tmp/erp-analysis";

    /** 清理脚本的结构化结果标记；只有完整校验通过才打印 OK。 */
    static final String OK_MARKER = "__ANALYSIS_RESULT__:OK";
    static final String FAILED_MARKER = "__ANALYSIS_RESULT__:FAILED:";
    /**
     * 清理当前容器的分析进程、可写文件并重建空目录。
     *
     * <p>脚本自身捕获所有异常并输出结构化结果；成功标记只在全部校验通过后打印，
     * 响应会被沙箱服务包一层 JSON，不能只依赖行首锚定；必须同时要求 OK 标记、排除失败标记和 traceback。</p>
     */
    static final String PREPARE = """
            import glob, os, signal, stat, time
            root = '%s'
            uid = %d
            gid = %d
            ok_marker = '%s'
            failed_marker = '%s'

            def remove(path, owner_only=False):
                try:
                    info = os.lstat(path)
                except FileNotFoundError:
                    return
                if stat.S_ISLNK(info.st_mode) or not stat.S_ISDIR(info.st_mode):
                    if not owner_only or info.st_uid == uid:
                        os.unlink(path)
                    return
                if owner_only and info.st_uid != uid:
                    return
                for entry in os.scandir(path):
                    remove(entry.path, owner_only)
                if not owner_only or os.lstat(path).st_uid == uid:
                    os.rmdir(path)

            def purge(path):
                try:
                    info = os.lstat(path)
                except FileNotFoundError:
                    return
                if stat.S_ISLNK(info.st_mode) or not stat.S_ISDIR(info.st_mode):
                    if info.st_uid == uid:
                        try:
                            os.unlink(path)
                        except FileNotFoundError:
                            pass
                    return
                try:
                    entries = list(os.scandir(path))
                except (FileNotFoundError, PermissionError):
                    return
                for entry in entries:
                    purge(entry.path)
                if os.lstat(path).st_uid == uid:
                    try:
                        os.rmdir(path)
                    except OSError:
                        pass

            def process_state(pid):
                try:
                    with open('/proc/%%d/stat' %% pid) as source:
                        return source.read().split()[2]
                except (FileNotFoundError, ProcessLookupError, IndexError):
                    return None

            def kill_analysis_processes():
                for _ in range(40):
                    alive = []
                    for path in glob.glob('/proc/[0-9]*'):
                        try:
                            pid = int(os.path.basename(path))
                            if pid == os.getpid() or os.stat(path).st_uid != uid:
                                continue
                            state = process_state(pid)
                            if state is not None and state not in ('Z', 'X'):
                                os.kill(pid, signal.SIGKILL)
                                alive.append(pid)
                        except (FileNotFoundError, ProcessLookupError, PermissionError, ValueError):
                            continue
                    if not alive:
                        return True
                    time.sleep(0.05)
                return False

            try:
                # 先停止分析进程，再清理它们可能正在写入的文件，避免清理后又产生新文件。
                if not kill_analysis_processes():
                    raise RuntimeError('analysis user processes remain')
                # 只清理分析 UID 在容器临时目录中的内容，不按 UID 清理宿主机。
                for base in ('/tmp', '/var/tmp', '/dev/shm', '/run/lock', '/var/lock'):
                    if os.path.isdir(base):
                        purge(base)
                # 工作目录不论当前所有者都清空，避免服务端写入的文件留给下一任务。
                if os.path.lexists(root):
                    remove(root)
                for name, owner in (('input', 0), ('output', uid), ('home', uid), ('tmp', uid)):
                    path = os.path.join(root, name)
                    os.makedirs(path, exist_ok=True)
                    os.chown(path, owner, gid)
                    os.chmod(path, 0o755 if name == 'input' else 0o777)
                if not kill_analysis_processes():
                    raise RuntimeError('analysis user processes remain')
                if set(os.listdir(root)) != {'input', 'output', 'home', 'tmp'}:
                    raise RuntimeError('analysis workspace has unexpected entries')
                for name in ('input', 'output', 'home', 'tmp'):
                    if os.listdir(os.path.join(root, name)):
                        raise RuntimeError('analysis workspace is not empty')
                print(ok_marker)
            except Exception as exc:
                print(failed_marker + type(exc).__name__)
            """.formatted(ROOT, ANALYSIS_UID, ANALYSIS_GID, OK_MARKER, FAILED_MARKER);

    /** 成功标记必须存在、失败标记和 traceback 必须不存在；失败 traceback 常会带出源码行。 */
    static boolean isCleanResponse(String response) {
        return response != null
                && response.contains(OK_MARKER)
                && !response.contains(FAILED_MARKER)
                && !response.contains("Traceback (most recent call last)");
    }

    private AnalysisSandboxLayout() {
    }
}