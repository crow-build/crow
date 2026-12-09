//! Unified Unix-domain socket and TCP loopback stream transport for `crow-daemon`.

use std::io::{self, Read, Write};
use std::net::{Shutdown, TcpStream, ToSocketAddrs};
use std::time::Duration;

#[cfg(unix)]
use std::os::unix::net::UnixStream;

use crate::discovery::{DaemonInfo, TransportKind};
use crate::protocol::{self, ProtocolError};

/// Stream connected to a `crow-daemon` endpoint (`AF_UNIX` on Unix, loopback TCP on Windows/TCP).
pub enum DaemonStream {
    #[cfg(unix)]
    Unix {
        stream: UnixStream,
        has_read_timeout: bool,
    },
    Tcp {
        stream: TcpStream,
        has_read_timeout: bool,
    },
}

impl DaemonStream {
    /// Connects to the endpoint advertised in `info`.
    pub fn connect(info: &DaemonInfo, timeout: Duration) -> io::Result<Self> {
        match info.transport {
            TransportKind::Unix => Self::connect_unix(&info.endpoint, timeout),
            TransportKind::Tcp => Self::connect_tcp(&info.endpoint, timeout),
        }
    }

    #[cfg(unix)]
    fn connect_unix(endpoint: &str, timeout: Duration) -> io::Result<Self> {
        let stream = UnixStream::connect(endpoint)?;
        stream.set_read_timeout(Some(timeout))?;
        stream.set_write_timeout(Some(timeout))?;
        Ok(DaemonStream::Unix {
            stream,
            has_read_timeout: true,
        })
    }

    #[cfg(not(unix))]
    fn connect_unix(_endpoint: &str, _timeout: Duration) -> io::Result<Self> {
        Err(io::Error::new(
            io::ErrorKind::Unsupported,
            "AF_UNIX transport is not supported on this platform",
        ))
    }

    fn connect_tcp(endpoint: &str, timeout: Duration) -> io::Result<Self> {
        let mut addrs = endpoint.to_socket_addrs()?;
        let addr = addrs.next().ok_or_else(|| {
            io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("could not resolve TCP endpoint '{endpoint}'"),
            )
        })?;
        if !addr.ip().is_loopback() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                format!("refusing non-loopback daemon TCP endpoint '{endpoint}'"),
            ));
        }
        let stream = TcpStream::connect_timeout(&addr, timeout)?;
        let _ = stream.set_nodelay(true);
        stream.set_read_timeout(Some(timeout))?;
        stream.set_write_timeout(Some(timeout))?;
        Ok(DaemonStream::Tcp {
            stream,
            has_read_timeout: true,
        })
    }

    /// Configures read timeout (`None` disables timeout for long-running streaming builds and
    /// switches Unix reads to 50 ms `poll(2)` slices so `SIGINT` cancels immediately).
    pub fn set_read_timeout(&mut self, timeout: Option<Duration>) -> io::Result<()> {
        match self {
            #[cfg(unix)]
            DaemonStream::Unix {
                stream,
                has_read_timeout,
            } => {
                *has_read_timeout = timeout.is_some();
                stream.set_read_timeout(timeout)
            }
            DaemonStream::Tcp {
                stream,
                has_read_timeout,
            } => {
                *has_read_timeout = timeout.is_some();
                stream.set_read_timeout(timeout)
            }
        }
    }

    /// Clones the underlying socket handle so one thread can read while another writes.
    pub fn try_clone(&self) -> io::Result<Self> {
        match self {
            #[cfg(unix)]
            DaemonStream::Unix {
                stream,
                has_read_timeout,
            } => Ok(DaemonStream::Unix {
                stream: stream.try_clone()?,
                has_read_timeout: *has_read_timeout,
            }),
            DaemonStream::Tcp {
                stream,
                has_read_timeout,
            } => Ok(DaemonStream::Tcp {
                stream: stream.try_clone()?,
                has_read_timeout: *has_read_timeout,
            }),
        }
    }

    /// Shuts down the read, write, or both halves of the underlying socket.
    pub fn shutdown(&self, how: Shutdown) -> io::Result<()> {
        match self {
            #[cfg(unix)]
            DaemonStream::Unix { stream, .. } => stream.shutdown(how),
            DaemonStream::Tcp { stream, .. } => stream.shutdown(how),
        }
    }
}

#[cfg(unix)]
fn wait_readable_interruptible(fd: i32) -> io::Result<()> {
    loop {
        if crate::term::is_interrupted() {
            return Err(io::Error::new(io::ErrorKind::Interrupted, "interrupted"));
        }
        match crate::term::poll_readable(fd, 50) {
            Ok(true) => return Ok(()),
            Ok(false) => continue,
            Err(err) if err.kind() == io::ErrorKind::Interrupted => {
                if crate::term::is_interrupted() {
                    return Err(err);
                }
                continue;
            }
            Err(err) => return Err(err),
        }
    }
}

impl Read for DaemonStream {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        #[cfg(unix)]
        {
            use std::os::unix::io::AsRawFd;
            let (fd, has_timeout) = match self {
                DaemonStream::Unix {
                    stream,
                    has_read_timeout,
                } => (stream.as_raw_fd(), *has_read_timeout),
                DaemonStream::Tcp {
                    stream,
                    has_read_timeout,
                } => (stream.as_raw_fd(), *has_read_timeout),
            };
            if !has_timeout {
                wait_readable_interruptible(fd)?;
            }
        }
        match self {
            #[cfg(unix)]
            DaemonStream::Unix { stream, .. } => stream.read(buf),
            DaemonStream::Tcp { stream, .. } => stream.read(buf),
        }
    }
}

impl Write for DaemonStream {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        match self {
            #[cfg(unix)]
            DaemonStream::Unix { stream, .. } => stream.write(buf),
            DaemonStream::Tcp { stream, .. } => stream.write(buf),
        }
    }

    fn flush(&mut self) -> io::Result<()> {
        match self {
            #[cfg(unix)]
            DaemonStream::Unix { stream, .. } => stream.flush(),
            DaemonStream::Tcp { stream, .. } => stream.flush(),
        }
    }
}

/// Connects to `info` and completes the mandatory `HELLO` authentication handshake.
pub fn connect_and_handshake(
    info: &DaemonInfo,
    handshake_timeout: Duration,
) -> Result<DaemonStream, ProtocolError> {
    let mut stream = DaemonStream::connect(info, handshake_timeout)?;
    protocol::hello_handshake(&mut stream, &info.token)?;
    Ok(stream)
}

/// Connects to `info` and completes `HELLO` without aborting on `term::is_interrupted()`,
/// bounded strictly by `timeout` (used to deliver `build/cancel` after Ctrl-C).
pub fn connect_and_handshake_uninterruptible(
    info: &DaemonInfo,
    timeout: Duration,
) -> Result<DaemonStream, ProtocolError> {
    let mut stream = DaemonStream::connect(info, timeout)?;
    protocol::hello_handshake_uninterruptible(&mut stream, &info.token)?;
    Ok(stream)
}
