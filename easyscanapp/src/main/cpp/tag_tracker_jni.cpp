// Real-time sub-pixel ArUco (DICT_4X4_50) 3D Tag Constellation + Hybrid VIO+Tags Tracker.
// Uses OpenCV's built-in ArucoDetector (CORNER_REFINE_SUBPIX) + SOLVEPNP_IPPE_SQUARE +
// SOLVEPNP_SQPNP + solvePnPRefineLM + multi-view DLT corner triangulation with exact
// metric square Procrustes projection, and SE(3) drift-correction fusion with SuperVINS VIO.
#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <map>
#include <memory>
#include <mutex>
#include <unordered_map>
#include <vector>

#include <opencv2/calib3d.hpp>
#include <opencv2/core.hpp>
#include <opencv2/imgproc.hpp>
#include <opencv2/objdetect/aruco_detector.hpp>

#define TAG_LOG(...) __android_log_print(ANDROID_LOG_INFO, "TagTracker", __VA_ARGS__)
#define TAG_LOGW(...) __android_log_print(ANDROID_LOG_WARN, "TagTracker", __VA_ARGS__)

namespace {

constexpr int DET_STRIDE = 12; // [id, c0x,c0y, c1x,c1y, c2x,c2y, c3x,c3y, cx,cy, mappedFlag]
constexpr int MAX_OBS_PER_TAG = 10;
constexpr double MIN_TRIANG_BASELINE_M = 0.03;   // 3 cm camera motion before locking multi-view triangulation
constexpr double MIN_OBS_SPACING_M = 0.015;      // 1.5 cm minimum camera spacing between stored observations
constexpr double MAX_REPROJ_ERR_PX = 3.5;

// Pose source codes written to outStats[6]:
constexpr double POSE_SRC_NONE = 0.0;
constexpr double POSE_SRC_TAGS_ONLY = 1.0;
constexpr double POSE_SRC_HYBRID_LOCKED = 2.0;   // VIO + Tags active, tags currently correcting VIO drift
constexpr double POSE_SRC_HYBRID_BRIDGE = 3.0;   // VIO + Tags active, VIO smoothly bridging between tags

struct TagObs {
    cv::Matx33d R;                 // world -> camera
    cv::Vec3d t;                   // world -> camera (m)
    cv::Vec3d camCentre;           // -R^T t in world (m)
    std::array<cv::Point2d, 4> normPts; // undistorted normalized rays (x/z, y/z)
};

struct MappedTag {
    int id = -1;
    std::array<cv::Point3d, 4> cornersW; // exact s x s square in world metres
    bool triangulated = false;           // true once refined by multi-view DLT
    int ippeCount = 0;
    std::vector<TagObs> obs;
};

struct TagTrackerState {
    std::mutex mtx;
    double tagSizeM = 0.012; // default 12.0 mm
    cv::aruco::ArucoDetector detector;
    std::map<int, MappedTag> map;
    bool hasLastPose = false;
    cv::Mat lastRvec;
    cv::Mat lastTvec;
    int anchorId = -1;

    // Hybrid VIO + Tags rigid drift correction:
    // T_cam<-world_corrected = T_cam<-vio * T_drift, where T_drift = (driftR, driftT).
    bool hybridMapActive = false;
    cv::Matx33d driftR = cv::Matx33d::eye();
    cv::Vec3d driftT = cv::Vec3d(0.0, 0.0, 0.0);

    explicit TagTrackerState(double sizeMm) {
        tagSizeM = std::clamp(sizeMm, 4.0, 200.0) * 1e-3;
        cv::aruco::DetectorParameters params;
        params.cornerRefinementMethod = cv::aruco::CORNER_REFINE_SUBPIX;
        params.cornerRefinementWinSize = 5;
        params.cornerRefinementMaxIterations = 30;
        params.cornerRefinementMinAccuracy = 0.01;
        // Tune for small 12 mm tags (~20-60 px wide at 30-50 cm distance)
        params.minMarkerPerimeterRate = 0.02;
        params.maxMarkerPerimeterRate = 2.0;
        params.adaptiveThreshWinSizeMin = 5;
        params.adaptiveThreshWinSizeMax = 25;
        params.adaptiveThreshWinSizeStep = 6;
        params.polygonalApproxAccuracyRate = 0.04;
        detector = cv::aruco::ArucoDetector(
            cv::aruco::getPredefinedDictionary(cv::aruco::DICT_4X4_50),
            params);
    }

    void reset() {
        map.clear();
        hasLastPose = false;
        lastRvec.release();
        lastTvec.release();
        anchorId = -1;
        hybridMapActive = false;
        driftR = cv::Matx33d::eye();
        driftT = cv::Vec3d(0.0, 0.0, 0.0);
    }
};

std::mutex g_reg_mtx;
jlong g_next_handle = 1;
std::unordered_map<jlong, std::shared_ptr<TagTrackerState>> g_registry;

std::shared_ptr<TagTrackerState> lookup(jlong handle) {
    std::lock_guard<std::mutex> lk(g_reg_mtx);
    auto it = g_registry.find(handle);
    return it == g_registry.end() ? nullptr : it->second;
}

// Local 3D corners matching OpenCV SOLVEPNP_IPPE_SQUARE exact order.
std::array<cv::Point3d, 4> localSquareCorners(double s) {
    const double h = s * 0.5;
    return {
        cv::Point3d(-h,  h, 0.0),
        cv::Point3d( h,  h, 0.0),
        cv::Point3d( h, -h, 0.0),
        cv::Point3d(-h, -h, 0.0),
    };
}

// Exact projective center of a quad: intersection of diagonals (c0-c2) and (c1-c3).
cv::Point2f projectiveCenter(const std::vector<cv::Point2f>& c) {
    const double x0 = c[0].x, y0 = c[0].y;
    const double x1 = c[1].x, y1 = c[1].y;
    const double x2 = c[2].x, y2 = c[2].y;
    const double x3 = c[3].x, y3 = c[3].y;
    const double dx1 = x2 - x0, dy1 = y2 - y0;
    const double dx2 = x3 - x1, dy2 = y3 - y1;
    const double denom = dx1 * dy2 - dy1 * dx2;
    if (std::abs(denom) > 1e-6) {
        const double u = ((x1 - x0) * dy2 - (y1 - y0) * dx2) / denom;
        if (u > 0.05 && u < 0.95) {
            return cv::Point2f(static_cast<float>(x0 + u * dx1), static_cast<float>(y0 + u * dy1));
        }
    }
    return cv::Point2f(
        0.25f * (c[0].x + c[1].x + c[2].x + c[3].x),
        0.25f * (c[0].y + c[1].y + c[2].y + c[3].y));
}

double quadAreaPx(const std::vector<cv::Point2f>& c) {
    double a = 0.0;
    for (int i = 0; i < 4; ++i) {
        const int j = (i + 1) & 3;
        a += double(c[i].x) * c[j].y - double(c[j].x) * c[i].y;
    }
    return std::abs(a) * 0.5;
}

double rotationAngleDeg(const cv::Matx33d& R0, const cv::Matx33d& R1) {
    const cv::Matx33d dR = R0.t() * R1;
    const double tr = std::clamp((dR(0, 0) + dR(1, 1) + dR(2, 2) - 1.0) * 0.5, -1.0, 1.0);
    return std::acos(tr) * (180.0 / M_PI);
}

// Geodesic SE(3) blend on SO(3) x R^3: alpha=0 -> (R0,t0), alpha=1 -> (R1,t1).
void blendSe3(
    const cv::Matx33d& R0, const cv::Vec3d& t0,
    const cv::Matx33d& R1, const cv::Vec3d& t1,
    double alpha,
    cv::Matx33d& Rout, cv::Vec3d& tout) {
    const double a = std::clamp(alpha, 0.0, 1.0);
    cv::Mat dR_m(R0.t() * R1);
    cv::Mat rv;
    cv::Rodrigues(dR_m, rv);
    rv *= a;
    cv::Mat stepR_m;
    cv::Rodrigues(rv, stepR_m);
    Rout = R0 * cv::Matx33d(stepR_m);
    tout = (1.0 - a) * t0 + a * t1;
}

bool parsePose16(const double* p16, cv::Matx33d& R, cv::Vec3d& t) {
    for (int i = 0; i < 16; ++i) {
        if (!std::isfinite(p16[i])) return false;
    }
    R = cv::Matx33d(
        p16[0], p16[1], p16[2],
        p16[4], p16[5], p16[6],
        p16[8], p16[9], p16[10]);
    t = cv::Vec3d(p16[3], p16[7], p16[11]);
    // Verify R is reasonably orthonormal (det ~ +1).
    const double det = cv::determinant(R);
    return std::abs(det - 1.0) < 0.15;
}

void writePose16Rt(const cv::Matx33d& R, const cv::Vec3d& t, double* out16) {
    out16[0]  = R(0, 0); out16[1]  = R(0, 1); out16[2]  = R(0, 2); out16[3]  = t[0];
    out16[4]  = R(1, 0); out16[5]  = R(1, 1); out16[6]  = R(1, 2); out16[7]  = t[1];
    out16[8]  = R(2, 0); out16[9]  = R(2, 1); out16[10] = R(2, 2); out16[11] = t[2];
    out16[12] = 0.0;     out16[13] = 0.0;     out16[14] = 0.0;     out16[15] = 1.0;
}

double computeReprojRms(
    const std::vector<cv::Point3d>& objPts,
    const std::vector<cv::Point2d>& imgPts,
    const cv::Mat& rvec,
    const cv::Mat& tvec,
    const cv::Mat& K,
    const cv::Mat& dist) {
    if (objPts.empty() || objPts.size() != imgPts.size()) return 1e9;
    std::vector<cv::Point2d> proj;
    cv::projectPoints(objPts, rvec, tvec, K, dist, proj);
    double sumSq = 0.0;
    for (size_t i = 0; i < proj.size(); ++i) {
        const double dx = proj[i].x - imgPts[i].x;
        const double dy = proj[i].y - imgPts[i].y;
        sumSq += dx * dx + dy * dy;
    }
    return std::sqrt(sumSq / double(proj.size()));
}

// Project 4 arbitrary 3D world corners onto the closest exact rigid s x s square.
bool projectToRigidSquare(
    const std::array<cv::Point3d, 4>& raw,
    double s,
    std::array<cv::Point3d, 4>& out,
    double maxScaleRelErr = 0.25) {
    cv::Vec3d p[4];
    cv::Vec3d centre(0, 0, 0);
    for (int i = 0; i < 4; ++i) {
        p[i] = cv::Vec3d(raw[i].x, raw[i].y, raw[i].z);
        if (!std::isfinite(p[i][0]) || !std::isfinite(p[i][1]) || !std::isfinite(p[i][2])) return false;
        centre += p[i];
    }
    centre *= 0.25;

    double edgeSum = 0.0;
    for (int i = 0; i < 4; ++i) {
        edgeSum += cv::norm(p[(i + 1) & 3] - p[i]);
    }
    const double meanEdge = edgeSum * 0.25;
    if (meanEdge <= 1e-6 || std::abs(meanEdge - s) / s > maxScaleRelErr) return false;

    cv::Vec3d ex = (p[1] - p[0]) + (p[2] - p[3]);
    cv::Vec3d eyRaw = (p[0] - p[3]) + (p[1] - p[2]);
    const double nx = cv::norm(ex);
    const double ny = cv::norm(eyRaw);
    if (nx < 1e-9 || ny < 1e-9) return false;
    ex /= nx;
    cv::Vec3d ez = ex.cross(eyRaw);
    const double nz = cv::norm(ez);
    if (nz < 1e-9) return false;
    ez /= nz;
    cv::Vec3d ey = ez.cross(ex);
    const double ny2 = cv::norm(ey);
    if (ny2 < 1e-9) return false;
    ey /= ny2;

    const double h = s * 0.5;
    const cv::Vec3d q[4] = {
        centre - h * ex + h * ey,
        centre + h * ex + h * ey,
        centre + h * ex - h * ey,
        centre - h * ex - h * ey,
    };
    for (int i = 0; i < 4; ++i) out[i] = cv::Point3d(q[i][0], q[i][1], q[i][2]);
    return true;
}

// Linear DLT triangulation of one 3D point from multiple normalized camera observations.
bool triangulateCornerDlt(const std::vector<TagObs>& obs, int cornerIdx, cv::Point3d& outPt) {
    if (obs.size() < 2) return false;
    cv::Mat A(static_cast<int>(obs.size()) * 2, 4, CV_64F);
    int row = 0;
    for (const auto& o : obs) {
        const double u = o.normPts[cornerIdx].x;
        const double v = o.normPts[cornerIdx].y;
        const double p00 = o.R(0, 0), p01 = o.R(0, 1), p02 = o.R(0, 2), p03 = o.t[0];
        const double p10 = o.R(1, 0), p11 = o.R(1, 1), p12 = o.R(1, 2), p13 = o.t[1];
        const double p20 = o.R(2, 0), p21 = o.R(2, 1), p22 = o.R(2, 2), p23 = o.t[2];
        A.at<double>(row, 0) = u * p20 - p00;
        A.at<double>(row, 1) = u * p21 - p01;
        A.at<double>(row, 2) = u * p22 - p02;
        A.at<double>(row, 3) = u * p23 - p03;
        A.at<double>(row + 1, 0) = v * p20 - p10;
        A.at<double>(row + 1, 1) = v * p21 - p11;
        A.at<double>(row + 1, 2) = v * p22 - p12;
        A.at<double>(row + 1, 3) = v * p23 - p13;
        row += 2;
    }
    cv::Mat w, uMat, vt;
    cv::SVD::compute(A, w, uMat, vt, cv::SVD::MODIFY_A);
    const double h = vt.at<double>(3, 3);
    if (std::abs(h) < 1e-12) return false;
    cv::Vec3d X(vt.at<double>(3, 0) / h, vt.at<double>(3, 1) / h, vt.at<double>(3, 2) / h);
    if (!std::isfinite(X[0]) || !std::isfinite(X[1]) || !std::isfinite(X[2])) return false;

    double maxCosAngle = 1.0;
    for (size_t i = 0; i < obs.size(); ++i) {
        const cv::Vec3d pc = obs[i].R * X + obs[i].t;
        if (pc[2] <= 0.03 || pc[2] > 5.0) return false;
        cv::Vec3d r1 = X - obs[i].camCentre;
        const double n1 = cv::norm(r1);
        if (n1 < 1e-6) return false;
        r1 /= n1;
        for (size_t j = i + 1; j < obs.size(); ++j) {
            cv::Vec3d r2 = X - obs[j].camCentre;
            const double n2 = cv::norm(r2);
            if (n2 < 1e-6) continue;
            r2 /= n2;
            const double c = std::clamp(r1.dot(r2), -1.0, 1.0);
            if (c < maxCosAngle) maxCosAngle = c;
        }
    }
    if (maxCosAngle > std::cos(3.0 * M_PI / 180.0)) return false;
    outPt = cv::Point3d(X[0], X[1], X[2]);
    return true;
}

// Compute camera-to-marker pose for a single tag via IPPE_SQUARE.
bool solveSingleTagIppe(
    const std::vector<cv::Point2f>& cornersPx,
    double tagSizeM,
    const cv::Mat& K,
    const cv::Mat& dist,
    cv::Mat& rvecOut,
    cv::Mat& tvecOut,
    double& errOut,
    double& ambiguityRatioOut) {
    const auto localArr = localSquareCorners(tagSizeM);
    std::vector<cv::Point3d> obj(localArr.begin(), localArr.end());
    std::vector<cv::Point2d> img(4);
    for (int i = 0; i < 4; ++i) img[i] = cv::Point2d(cornersPx[i].x, cornersPx[i].y);

    std::vector<cv::Mat> rvecs, tvecs;
    cv::Mat reprojErr;
    const int nSol = cv::solvePnPGeneric(
        obj, img, K, dist, rvecs, tvecs, false, cv::SOLVEPNP_IPPE_SQUARE, cv::noArray(), cv::noArray(), reprojErr);
    if (nSol <= 0) return false;

    int best = -1;
    double bestErr = 1e9;
    double secondErr = 1e9;
    for (int k = 0; k < nSol; ++k) {
        const double z = tvecs[k].at<double>(2);
        if (!std::isfinite(z) || z < 0.04 || z > 4.0) continue;
        const double e = reprojErr.empty()
            ? computeReprojRms(obj, img, rvecs[k], tvecs[k], K, dist)
            : reprojErr.at<double>(k);
        if (e < bestErr) {
            secondErr = bestErr;
            bestErr = e;
            best = k;
        } else if (e < secondErr) {
            secondErr = e;
        }
    }
    if (best < 0 || bestErr > MAX_REPROJ_ERR_PX) return false;
    rvecOut = rvecs[best].clone();
    tvecOut = tvecs[best].clone();
    errOut = bestErr;
    ambiguityRatioOut = (secondErr < 1e8 && secondErr > 1e-9) ? (bestErr / secondErr) : 0.0;
    return true;
}

// Solve camera pose T_cam<-world from currently visible mapped tags.
// When hasPrior is true, uses priorR to break single-tag IPPE planar-flip ambiguity.
bool solveConstellationPose(
    const TagTrackerState& st,
    const std::map<int, size_t>& uniqueDet,
    const std::vector<std::vector<cv::Point2f>>& corners,
    const cv::Mat& K,
    const cv::Mat& dist,
    bool hasPrior,
    const cv::Matx33d& priorR,
    cv::Mat& rvecOut,
    cv::Mat& tvecOut,
    double& rmsOut,
    int& visibleMappedOut) {
    std::vector<cv::Point3d> objPts;
    std::vector<cv::Point2d> imgPts;
    std::vector<int> matchedIds;
    for (const auto& kv : uniqueDet) {
        auto mit = st.map.find(kv.first);
        if (mit == st.map.end()) continue;
        matchedIds.push_back(kv.first);
        const auto& c = corners[kv.second];
        for (int k = 0; k < 4; ++k) {
            objPts.push_back(mit->second.cornersW[k]);
            imgPts.emplace_back(c[k].x, c[k].y);
        }
    }
    visibleMappedOut = static_cast<int>(matchedIds.size());
    if (visibleMappedOut == 0) return false;

    if (visibleMappedOut >= 2) {
        cv::Mat rv, tv;
        bool ok = cv::solvePnP(objPts, imgPts, K, dist, rv, tv, false, cv::SOLVEPNP_SQPNP);
        if (!ok && st.hasLastPose) {
            rv = st.lastRvec.clone();
            tv = st.lastTvec.clone();
            ok = cv::solvePnP(objPts, imgPts, K, dist, rv, tv, true, cv::SOLVEPNP_ITERATIVE);
        }
        if (!ok || !std::isfinite(tv.at<double>(2)) || tv.at<double>(2) <= 0.03) return false;

        cv::solvePnPRefineLM(objPts, imgPts, K, dist, rv, tv);
        double rms = computeReprojRms(objPts, imgPts, rv, tv, K, dist);
        if (rms > MAX_REPROJ_ERR_PX && visibleMappedOut >= 3) {
            std::vector<cv::Point3d> inlObj;
            std::vector<cv::Point2d> inlImg;
            std::vector<int> inliers;
            if (cv::solvePnPRansac(objPts, imgPts, K, dist, rv, tv, false, 80, 3.0f, 0.99, inliers, cv::SOLVEPNP_EPNP) &&
                inliers.size() >= 6) {
                for (int idx : inliers) {
                    inlObj.push_back(objPts[idx]);
                    inlImg.push_back(imgPts[idx]);
                }
                cv::solvePnPRefineLM(inlObj, inlImg, K, dist, rv, tv);
                rms = computeReprojRms(inlObj, inlImg, rv, tv, K, dist);
            }
        }
        if (rms > MAX_REPROJ_ERR_PX * 1.5 || tv.at<double>(2) <= 0.03 || tv.at<double>(2) >= 5.0) return false;
        rvecOut = rv;
        tvecOut = tv;
        rmsOut = rms;
        return true;
    }

    // Exactly 1 visible mapped tag: solve IPPE_SQUARE in tag-local frame and pick branch closest to priorR.
    const int mid = matchedIds[0];
    const auto& mtag = st.map.at(mid);
    const auto& c = corners[uniqueDet.at(mid)];
    const auto localArr = localSquareCorners(st.tagSizeM);
    std::vector<cv::Point3d> locObj(localArr.begin(), localArr.end());
    std::vector<cv::Point2d> img4(4);
    for (int k = 0; k < 4; ++k) img4[k] = cv::Point2d(c[k].x, c[k].y);

    cv::Vec3d p0(mtag.cornersW[0].x, mtag.cornersW[0].y, mtag.cornersW[0].z);
    cv::Vec3d p1(mtag.cornersW[1].x, mtag.cornersW[1].y, mtag.cornersW[1].z);
    cv::Vec3d p2(mtag.cornersW[2].x, mtag.cornersW[2].y, mtag.cornersW[2].z);
    cv::Vec3d p3(mtag.cornersW[3].x, mtag.cornersW[3].y, mtag.cornersW[3].z);
    cv::Vec3d cw = 0.25 * (p0 + p1 + p2 + p3);
    cv::Vec3d ex = cv::normalize((p1 - p0) + (p2 - p3));
    cv::Vec3d ez = cv::normalize(ex.cross((p0 - p3) + (p1 - p2)));
    cv::Vec3d ey = cv::normalize(ez.cross(ex));
    cv::Matx33d R_wt(
        ex[0], ey[0], ez[0],
        ex[1], ey[1], ez[1],
        ex[2], ey[2], ez[2]);

    std::vector<cv::Mat> rvecs, tvecs;
    cv::Mat errs;
    const int nSol = cv::solvePnPGeneric(
        locObj, img4, K, dist, rvecs, tvecs, false, cv::SOLVEPNP_IPPE_SQUARE, cv::noArray(), cv::noArray(), errs);
    int pick = -1;
    double bestScore = 1e9;
    cv::Mat pickRv, pickTv;
    for (int k = 0; k < nSol; ++k) {
        if (tvecs[k].at<double>(2) <= 0.04) continue;
        cv::Mat R_ct_m;
        cv::Rodrigues(rvecs[k], R_ct_m);
        cv::Matx33d R_ct(R_ct_m);
        cv::Vec3d t_ct(tvecs[k].at<double>(0), tvecs[k].at<double>(1), tvecs[k].at<double>(2));
        cv::Matx33d R_cw = R_ct * R_wt.t();
        cv::Vec3d t_cw = t_ct - R_cw * cw;
        cv::Mat rvW, tvW(3, 1, CV_64F);
        cv::Rodrigues(cv::Mat(R_cw), rvW);
        tvW.at<double>(0) = t_cw[0];
        tvW.at<double>(1) = t_cw[1];
        tvW.at<double>(2) = t_cw[2];
        const double e = computeReprojRms(objPts, imgPts, rvW, tvW, K, dist);
        if (e > MAX_REPROJ_ERR_PX) continue;
        double score = e;
        if (hasPrior) {
            score = e + 0.08 * rotationAngleDeg(priorR, R_cw);
        }
        if (score < bestScore) {
            bestScore = score;
            pick = k;
            pickRv = rvW;
            pickTv = tvW;
        }
    }
    if (pick < 0) return false;
    cv::solvePnPRefineLM(objPts, imgPts, K, dist, pickRv, pickTv);
    const double finalRms = computeReprojRms(objPts, imgPts, pickRv, pickTv, K, dist);
    if (finalRms > MAX_REPROJ_ERR_PX) return false;
    rvecOut = pickRv;
    tvecOut = pickTv;
    rmsOut = finalRms;
    return true;
}

// Grow and multi-view-triangulate the 3D tag constellation given a clean camera pose T_cam<-world.
void updateConstellationMap(
    TagTrackerState& st,
    const std::map<int, size_t>& uniqueDet,
    const std::vector<std::vector<cv::Point2f>>& corners,
    const cv::Matx33d& R_cw,
    const cv::Vec3d& t_cw,
    const cv::Mat& K,
    const cv::Mat& dist) {
    const cv::Matx33d R_wc = R_cw.t();
    const cv::Vec3d camCentre = -(R_wc * t_cw);

    for (const auto& kv : uniqueDet) {
        const int id = kv.first;
        if (!st.hybridMapActive && id == st.anchorId) continue; // in pure-tag mode, anchor stays fixed at origin
        const auto& c = corners[kv.second];
        if (quadAreaPx(c) < 120.0) continue;

        std::vector<cv::Point2f> undist;
        cv::undistortPoints(c, undist, K, dist);
        TagObs obs;
        obs.R = R_cw;
        obs.t = t_cw;
        obs.camCentre = camCentre;
        for (int k = 0; k < 4; ++k) obs.normPts[k] = cv::Point2d(undist[k].x, undist[k].y);

        auto it = st.map.find(id);
        if (it == st.map.end()) {
            cv::Mat rvTag, tvTag;
            double errTag = 1e9, amb = 1.0;
            if (solveSingleTagIppe(c, st.tagSizeM, K, dist, rvTag, tvTag, errTag, amb) &&
                errTag < 1.8) {
                cv::Mat R_ct_m;
                cv::Rodrigues(rvTag, R_ct_m);
                cv::Matx33d R_ct(R_ct_m);
                cv::Vec3d t_ct(tvTag.at<double>(0), tvTag.at<double>(1), tvTag.at<double>(2));
                const auto loc = localSquareCorners(st.tagSizeM);
                std::array<cv::Point3d, 4> worldC;
                for (int k = 0; k < 4; ++k) {
                    cv::Vec3d pc = R_ct * cv::Vec3d(loc[k].x, loc[k].y, loc[k].z) + t_ct;
                    cv::Vec3d pw = R_wc * (pc - t_cw);
                    worldC[k] = cv::Point3d(pw[0], pw[1], pw[2]);
                }
                std::array<cv::Point3d, 4> rigidC;
                if (projectToRigidSquare(worldC, st.tagSizeM, rigidC, 0.15)) {
                    MappedTag mt;
                    mt.id = id;
                    mt.cornersW = rigidC;
                    mt.triangulated = false;
                    mt.ippeCount = 1;
                    mt.obs.push_back(obs);
                    st.map[id] = std::move(mt);
                }
            }
        } else if (!it->second.triangulated || static_cast<int>(it->second.obs.size()) < MAX_OBS_PER_TAG) {
            auto& mt = it->second;
            bool farEnough = true;
            double maxBaseline = 0.0;
            for (const auto& prev : mt.obs) {
                const double d = cv::norm(camCentre - prev.camCentre);
                if (d < MIN_OBS_SPACING_M) farEnough = false;
                if (d > maxBaseline) maxBaseline = d;
            }
            if (farEnough && static_cast<int>(mt.obs.size()) < MAX_OBS_PER_TAG) {
                mt.obs.push_back(obs);
                if (mt.obs.size() >= 2 && maxBaseline >= MIN_TRIANG_BASELINE_M) {
                    std::array<cv::Point3d, 4> tri;
                    bool allOk = true;
                    for (int k = 0; k < 4; ++k) {
                        if (!triangulateCornerDlt(mt.obs, k, tri[k])) {
                            allOk = false;
                            break;
                        }
                    }
                    std::array<cv::Point3d, 4> rigidC;
                    if (allOk && projectToRigidSquare(tri, st.tagSizeM, rigidC, 0.20)) {
                        mt.cornersW = rigidC;
                        mt.triangulated = true;
                    }
                }
            }
        }
    }
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_rawmechatronics_easyscanner_NativeLib_nativeTagCreate(
    JNIEnv*, jclass, jdouble tagSizeMm) {
    auto st = std::make_shared<TagTrackerState>(tagSizeMm);
    std::lock_guard<std::mutex> lk(g_reg_mtx);
    const jlong h = g_next_handle++;
    g_registry[h] = std::move(st);
    TAG_LOG("created tag tracker handle=%lld size=%.1f mm", (long long)h, tagSizeMm);
    return h;
}

JNIEXPORT void JNICALL
Java_com_rawmechatronics_easyscanner_NativeLib_nativeTagDestroy(
    JNIEnv*, jclass, jlong handle) {
    std::shared_ptr<TagTrackerState> victim;
    {
        std::lock_guard<std::mutex> lk(g_reg_mtx);
        auto it = g_registry.find(handle);
        if (it != g_registry.end()) {
            victim = std::move(it->second);
            g_registry.erase(it);
        }
    }
    if (victim) {
        std::lock_guard<std::mutex> lk(victim->mtx);
        victim->reset();
    }
}

JNIEXPORT void JNICALL
Java_com_rawmechatronics_easyscanner_NativeLib_nativeTagReset(
    JNIEnv*, jclass, jlong handle) {
    auto st = lookup(handle);
    if (!st) return;
    std::lock_guard<std::mutex> lk(st->mtx);
    st->reset();
    TAG_LOG("reset tag constellation map");
}

JNIEXPORT void JNICALL
Java_com_rawmechatronics_easyscanner_NativeLib_nativeTagSetSize(
    JNIEnv*, jclass, jlong handle, jdouble tagSizeMm) {
    auto st = lookup(handle);
    if (!st) return;
    std::lock_guard<std::mutex> lk(st->mtx);
    const double nextM = std::clamp(tagSizeMm, 4.0, 200.0) * 1e-3;
    if (std::abs(nextM - st->tagSizeM) > 1e-6) {
        st->tagSizeM = nextM;
        st->reset();
    }
}

JNIEXPORT jint JNICALL
Java_com_rawmechatronics_easyscanner_NativeLib_nativeTagProcessFrame(
    JNIEnv* env, jclass,
    jlong handle,
    jobject yBufObj, jint yStride, jint width, jint height,
    jdouble fx, jdouble fy, jdouble cx, jdouble cy,
    jdoubleArray dist5Arr,
    jdoubleArray vioPose16Arr,
    jdoubleArray outPose16Arr,
    jfloatArray outDetArr,
    jdoubleArray outStatsArr) {
    auto st = lookup(handle);
    if (!st || !yBufObj || width <= 0 || height <= 0 || yStride < width) return 0;

    auto* yPtr = static_cast<uint8_t*>(env->GetDirectBufferAddress(yBufObj));
    const jlong yCap = env->GetDirectBufferCapacity(yBufObj);
    if (!yPtr || yCap < static_cast<jlong>(yStride) * (height - 1) + width) return 0;

    std::lock_guard<std::mutex> lk(st->mtx);
    const auto t0 = std::chrono::steady_clock::now();

    cv::Mat gray(height, width, CV_8UC1, yPtr, static_cast<size_t>(yStride));

    std::vector<int> ids;
    std::vector<std::vector<cv::Point2f>> corners;
    st->detector.detectMarkers(gray, corners, ids);

    const bool hasK = std::isfinite(fx) && std::isfinite(fy) && fx > 10.0 && fy > 10.0;
    cv::Mat K = (cv::Mat_<double>(3, 3) << fx, 0.0, cx, 0.0, fy, cy, 0.0, 0.0, 1.0);
    cv::Mat dist = cv::Mat::zeros(1, 5, CV_64F);
    if (dist5Arr != nullptr) {
        const jsize dn = env->GetArrayLength(dist5Arr);
        if (dn > 0) {
            double tmp[5] = {0, 0, 0, 0, 0};
            env->GetDoubleArrayRegion(dist5Arr, 0, std::min<jsize>(5, dn), tmp);
            for (int i = 0; i < 5; ++i) dist.at<double>(0, i) = std::isfinite(tmp[i]) ? tmp[i] : 0.0;
        }
    }

    // Optional live SuperVINS VIO pose (world -> camera, metres) for Hybrid VIO + Tags handheld mode.
    bool hasVio = false;
    cv::Matx33d R_vio = cv::Matx33d::eye();
    cv::Vec3d t_vio(0, 0, 0);
    if (vioPose16Arr != nullptr && env->GetArrayLength(vioPose16Arr) >= 16) {
        double vp[16];
        env->GetDoubleArrayRegion(vioPose16Arr, 0, 16, vp);
        hasVio = parsePose16(vp, R_vio, t_vio);
    }

    // Deduplicate ids within a frame (keep largest area if duplicates exist).
    std::map<int, size_t> uniqueDet;
    for (size_t i = 0; i < ids.size(); ++i) {
        if (corners[i].size() != 4) continue;
        const int id = ids[i];
        auto it = uniqueDet.find(id);
        if (it == uniqueDet.end() || quadAreaPx(corners[i]) > quadAreaPx(corners[it->second])) {
            uniqueDet[id] = i;
        }
    }

    bool poseValid = false;
    cv::Matx33d outR = cv::Matx33d::eye();
    cv::Vec3d outT(0, 0, 0);
    double reprojRms = 0.0;
    int visibleMapped = 0;
    double poseSource = POSE_SRC_NONE;

    if (hasVio) {
        // ── HYBRID VIO + TAGS (Handheld mode) ────────────────────────────────
        // If previous map was pure-tag-only, reset so landmarks live cleanly in gravity-aligned VIO world.
        if (!st->hybridMapActive && !st->map.empty()) {
            st->reset();
        }
        st->hybridMapActive = true;

        // Predicted drift-corrected pose from VIO: T_corr = T_vio * T_drift.
        cv::Matx33d R_corr = R_vio * st->driftR;
        cv::Vec3d t_corr = R_vio * st->driftT + t_vio;

        if (hasK && !uniqueDet.empty() && !st->map.empty()) {
            cv::Mat tagRv, tagTv;
            double tagRms = 1e9;
            int visMap = 0;
            if (solveConstellationPose(*st, uniqueDet, corners, K, dist, true, R_corr, tagRv, tagTv, tagRms, visMap)) {
                visibleMapped = visMap;
                cv::Mat R_tag_m;
                cv::Rodrigues(tagRv, R_tag_m);
                cv::Matx33d R_tag(R_tag_m);
                cv::Vec3d t_tag(tagTv.at<double>(0), tagTv.at<double>(1), tagTv.at<double>(2));

                // Measured VIO drift residual: T_drift_meas = T_vio^-1 * T_tag.
                const cv::Matx33d R_vio_inv = R_vio.t();
                const cv::Matx33d dR_meas = R_vio_inv * R_tag;
                const cv::Vec3d dt_meas = R_vio_inv * (t_tag - t_vio);

                // Sanity check against wild single-tag outliers; allow strong multi-tag loop closures!
                const double transJumpM = cv::norm(dt_meas - st->driftT);
                const double rotJumpDeg = rotationAngleDeg(st->driftR, dR_meas);
                const bool strongLoop = (visMap >= 2 && tagRms < 1.5);
                const bool saneUpdate = strongLoop
                    ? (transJumpM < 1.0 && rotJumpDeg < 45.0)
                    : (transJumpM < 0.15 && rotJumpDeg < 15.0 && tagRms < 1.6);

                if (saneUpdate) {
                    const double alpha = (visMap >= 2) ? 0.45 : 0.12;
                    cv::Matx33d nextDr;
                    cv::Vec3d nextDt;
                    blendSe3(st->driftR, st->driftT, dR_meas, dt_meas, alpha, nextDr, nextDt);
                    st->driftR = nextDr;
                    st->driftT = nextDt;
                    R_corr = R_vio * st->driftR;
                    t_corr = R_vio * st->driftT + t_vio;
                    reprojRms = tagRms;
                    poseSource = POSE_SRC_HYBRID_LOCKED;
                }
            }
        }

        // Always output a continuous, drift-corrected handheld pose!
        outR = R_corr;
        outT = t_corr;
        poseValid = true;
        if (poseSource == POSE_SRC_NONE) {
            poseSource = POSE_SRC_HYBRID_BRIDGE;
        }
        cv::Rodrigues(cv::Mat(outR), st->lastRvec);
        st->lastTvec = (cv::Mat_<double>(3, 1) << outT[0], outT[1], outT[2]);
        st->hasLastPose = true;

        // Grow / triangulate tags into the gravity-aligned world using the drift-corrected pose.
        // Because VIO bridges gaps, even newly discovered tags around the back of an object
        // join the exact same global 3D constellation!
        if (hasK && !uniqueDet.empty() && (poseSource == POSE_SRC_HYBRID_BRIDGE || reprojRms <= 2.2)) {
            updateConstellationMap(*st, uniqueDet, corners, outR, outT, K, dist);
        }
    } else if (hasK && !uniqueDet.empty()) {
        // ── TAGS ONLY (Turntable / IMU-free mode) ────────────────────────────
        if (st->hybridMapActive && !st->map.empty()) {
            st->reset();
        }
        st->hybridMapActive = false;

        if (st->map.empty()) {
            int bestId = -1;
            double bestArea = 0.0;
            cv::Mat bestR, bestT;
            double bestErr = 1e9;
            for (const auto& kv : uniqueDet) {
                const auto& c = corners[kv.second];
                const double area = quadAreaPx(c);
                if (area < 120.0) continue;
                cv::Mat rv, tv;
                double err = 1e9, amb = 1.0;
                if (solveSingleTagIppe(c, st->tagSizeM, K, dist, rv, tv, err, amb)) {
                    if (area > bestArea) {
                        bestArea = area;
                        bestId = kv.first;
                        bestR = rv;
                        bestT = tv;
                        bestErr = err;
                    }
                }
            }
            if (bestId >= 0) {
                MappedTag anchor;
                anchor.id = bestId;
                anchor.cornersW = localSquareCorners(st->tagSizeM);
                anchor.triangulated = true;
                st->map[bestId] = std::move(anchor);
                st->anchorId = bestId;
                cv::Mat Rm;
                cv::Rodrigues(bestR, Rm);
                outR = cv::Matx33d(Rm);
                outT = cv::Vec3d(bestT.at<double>(0), bestT.at<double>(1), bestT.at<double>(2));
                st->lastRvec = bestR.clone();
                st->lastTvec = bestT.clone();
                st->hasLastPose = true;
                reprojRms = bestErr;
                poseValid = true;
                visibleMapped = 1;
                poseSource = POSE_SRC_TAGS_ONLY;
            }
        } else {
            cv::Matx33d priorR = cv::Matx33d::eye();
            if (st->hasLastPose) {
                cv::Mat Rp;
                cv::Rodrigues(st->lastRvec, Rp);
                priorR = cv::Matx33d(Rp);
            }
            cv::Mat curRv, curTv;
            if (solveConstellationPose(*st, uniqueDet, corners, K, dist, st->hasLastPose, priorR, curRv, curTv, reprojRms, visibleMapped)) {
                cv::Mat Rm;
                cv::Rodrigues(curRv, Rm);
                outR = cv::Matx33d(Rm);
                outT = cv::Vec3d(curTv.at<double>(0), curTv.at<double>(1), curTv.at<double>(2));
                st->lastRvec = curRv.clone();
                st->lastTvec = curTv.clone();
                st->hasLastPose = true;
                poseValid = true;
                poseSource = POSE_SRC_TAGS_ONLY;
            }
        }

        if (poseValid && reprojRms <= 2.2) {
            updateConstellationMap(*st, uniqueDet, corners, outR, outT, K, dist);
        }
    }

    const auto t1 = std::chrono::steady_clock::now();
    const double detectMs = std::chrono::duration<double, std::milli>(t1 - t0).count();

    if (poseValid && outPose16Arr != nullptr && env->GetArrayLength(outPose16Arr) >= 16) {
        double p16[16];
        writePose16Rt(outR, outT, p16);
        env->SetDoubleArrayRegion(outPose16Arr, 0, 16, p16);
    }

    int written = 0;
    if (outDetArr != nullptr) {
        const int maxTags = env->GetArrayLength(outDetArr) / DET_STRIDE;
        std::vector<float> buf;
        buf.reserve(std::min<int>(maxTags, static_cast<int>(uniqueDet.size())) * DET_STRIDE);
        for (const auto& kv : uniqueDet) {
            if (written >= maxTags) break;
            const auto& c = corners[kv.second];
            const cv::Point2f ctr = projectiveCenter(c);
            auto mit = st->map.find(kv.first);
            const float mappedFlag = (mit == st->map.end()) ? 0.0f : (mit->second.triangulated ? 2.0f : 1.0f);
            buf.push_back(static_cast<float>(kv.first));
            for (int k = 0; k < 4; ++k) {
                buf.push_back(c[k].x);
                buf.push_back(c[k].y);
            }
            buf.push_back(ctr.x);
            buf.push_back(ctr.y);
            buf.push_back(mappedFlag);
            written++;
        }
        if (written > 0) {
            env->SetFloatArrayRegion(outDetArr, 0, written * DET_STRIDE, buf.data());
        }
    }

    if (outStatsArr != nullptr) {
        const jsize sn = env->GetArrayLength(outStatsArr);
        double stats[7] = {
            poseValid ? 1.0 : 0.0,
            static_cast<double>(uniqueDet.size()),
            static_cast<double>(visibleMapped),
            static_cast<double>(st->map.size()),
            reprojRms,
            detectMs,
            poseSource,
        };
        env->SetDoubleArrayRegion(outStatsArr, 0, std::min<jsize>(7, sn), stats);
    }
    return written;
}

} // extern "C"
